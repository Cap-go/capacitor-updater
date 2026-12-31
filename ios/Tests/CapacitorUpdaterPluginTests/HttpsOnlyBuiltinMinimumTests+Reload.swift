import XCTest
@testable import Capacitor
@testable import CapacitorUpdaterPlugin

extension HttpsOnlyBuiltinMinimumTests {
    /// Explicit reload rejects a below-floor pending bundle, clears it from the queue, and lets the next reload succeed.
    func testReloadRejectsBelowFloorBundleClearsQueueAndAllowsSubsequentReload() throws {
        try withStoredBundle(version: "1.9.9") { updater, bundle in
            XCTAssertTrue(updater.setNextBundle(next: bundle.getId()))
            let previousState = updater.captureResetState()
            let plugin = ReloadTrackingPlugin()
            install(updater, into: plugin)
            let previousQueueGeneration = plugin.queuedBundleGeneration
            var rejectionMessages: [String] = []
            var rejectionCodes: [String?] = []
            let firstCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-version-floor-first",
                methodName: "reload",
                options: [:],
                success: { _, _ in XCTFail("First reload must reject the below-floor bundle") },
                error: { error in
                    rejectionMessages.append(error?.message ?? "")
                    rejectionCodes.append(error?.code)
                }
            ))

            plugin.reload(firstCall)

            XCTAssertEqual(rejectionMessages, ["Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)"])
            XCTAssertEqual(rejectionCodes, ["VERSION_BELOW_NATIVE"])
            XCTAssertEqual(plugin.reloadCalls, 0)
            XCTAssertEqual(updater.captureResetState().currentBundlePath, previousState.currentBundlePath)
            XCTAssertEqual(updater.captureResetState().fallbackBundleId, previousState.fallbackBundleId)
            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
            XCTAssertEqual(plugin.queuedBundleGeneration, previousQueueGeneration + 1)
            XCTAssertTrue(updater.bundleExists(id: bundle.getId()))
            XCTAssertEqual(updater.getBundleInfo(id: bundle.getId()).getStatus(), BundleStatus.PENDING.storedValue)
            XCTAssertEqual(updater.sentStatsActions, ["set_next", "version_below_native"])

            var secondResolved = false
            let secondCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-version-floor-second",
                methodName: "reload",
                options: [:],
                success: { _, _ in secondResolved = true },
                error: { error in XCTFail("Second reload must succeed cleanly, got: \(error?.message ?? "")") }
            ))

            plugin.reload(secondCall)

            XCTAssertTrue(secondResolved)
            XCTAssertEqual(plugin.reloadCalls, 1)
            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
            XCTAssertEqual(updater.sentStatsActions, ["set_next", "version_below_native"])
        }
    }

    /// Clearing a below-floor queued bundle keeps the active bundle and does not break valid pending or builtin reloads.
    func testReloadBelowFloorClearPreservesActiveBundleValidPendingAndBuiltinReload() throws {
        try withStoredBundle(version: "1.9.9") { updater, belowFloor in
            let active = BundleInfo(id: UUID().uuidString, version: "2.1.0", status: .SUCCESS, downloaded: Date(), checksum: "active")
            let validNext = BundleInfo(id: UUID().uuidString, version: "2.2.0", status: .SUCCESS, downloaded: Date(), checksum: "valid")
            try saveFixtureBundles([active, validNext], in: updater)

            let plugin = ReloadTrackingPlugin()
            install(updater, into: plugin)
            XCTAssertTrue(updater.set(id: active.getId()))
            XCTAssertTrue(updater.setNextBundle(next: belowFloor.getId()))

            var rejectionCodes: [String?] = []
            let rejectCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-below-floor-active",
                methodName: "reload",
                options: [:],
                success: { _, _ in XCTFail("Reload must reject the below-floor bundle") },
                error: { error in rejectionCodes.append(error?.code) }
            ))
            plugin.reload(rejectCall)

            XCTAssertEqual(rejectionCodes, ["VERSION_BELOW_NATIVE"])
            XCTAssertEqual(plugin.reloadCalls, 0)
            XCTAssertEqual(updater.getCurrentBundleId(), active.getId())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

            var activeReloadResolved = false
            let activeReloadCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-keep-active",
                methodName: "reload",
                options: [:],
                success: { _, _ in activeReloadResolved = true },
                error: { error in XCTFail("Subsequent reload must succeed cleanly, got: \(error?.message ?? "")") }
            ))
            plugin.reload(activeReloadCall)

            XCTAssertTrue(activeReloadResolved)
            XCTAssertEqual(plugin.reloadCalls, 1)
            XCTAssertEqual(updater.getCurrentBundleId(), active.getId())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

            XCTAssertTrue(updater.setNextBundle(next: validNext.getId()))
            var validReloadResolved = false
            let validReloadCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-valid-next",
                methodName: "reload",
                options: [:],
                success: { _, _ in validReloadResolved = true },
                error: { error in XCTFail("Valid pending reload must succeed, got: \(error?.message ?? "")") }
            ))
            plugin.reload(validReloadCall)

            XCTAssertTrue(validReloadResolved)
            XCTAssertEqual(plugin.reloadCalls, 2)
            XCTAssertEqual(updater.getCurrentBundleId(), validNext.getId())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

            XCTAssertTrue(updater.setNextBundle(next: BundleInfo.ID_BUILTIN))
            var builtinReloadResolved = false
            let builtinReloadCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-builtin-next",
                methodName: "reload",
                options: [:],
                success: { _, _ in builtinReloadResolved = true },
                error: { error in XCTFail("Builtin pending reload must succeed, got: \(error?.message ?? "")") }
            ))
            plugin.reload(builtinReloadCall)

            XCTAssertTrue(builtinReloadResolved)
            XCTAssertEqual(plugin.reloadCalls, 3)
            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        }
    }

    /// Clearing a below-floor queue entry during a failing direct update must not suppress requeueing the download,
    /// whereas a replacement queued by next() must still be kept.
    func testDirectUpdateFailureStillRequeuesWhenReloadClearedBelowFloorQueue() throws {
        try withStoredBundle(version: "1.9.9") { updater, belowFloor in
            let validDownload = BundleInfo(
                id: UUID().uuidString,
                version: "2.2.0",
                status: .SUCCESS,
                downloaded: Date(),
                checksum: "download"
            )
            let appReplacement = BundleInfo(
                id: UUID().uuidString,
                version: "2.3.0",
                status: .SUCCESS,
                downloaded: Date(),
                checksum: "replacement"
            )
            try saveFixtureBundles([validDownload, appReplacement], in: updater)

            let plugin = ReloadTrackingPlugin()
            install(updater, into: plugin)
            XCTAssertTrue(updater.setNextBundle(next: belowFloor.getId()))

            var rejectionCodes: [String?] = []
            let rejectCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-during-direct-update",
                methodName: "reload",
                options: [:],
                success: { _, _ in XCTFail("Reload must reject the below-floor bundle") },
                error: { error in rejectionCodes.append(error?.code) }
            ))
            plugin.onReloadCurrentBundle = {
                plugin.onReloadCurrentBundle = nil
                plugin.reload(rejectCall)
                return false
            }

            let clearedResult = plugin.applyDownloadedBundleForDirectUpdate(validDownload)

            XCTAssertEqual(clearedResult, .failed)
            XCTAssertEqual(rejectionCodes, ["VERSION_BELOW_NATIVE"])
            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

            var nextResolved = false
            let nextCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "next-during-direct-update",
                methodName: "next",
                options: ["id": appReplacement.getId()],
                success: { _, _ in nextResolved = true },
                error: { error in XCTFail("next() must succeed, got: \(error?.message ?? "")") }
            ))
            plugin.onReloadCurrentBundle = {
                plugin.onReloadCurrentBundle = nil
                plugin.next(nextCall)
                return false
            }

            let replacementResult = plugin.applyDownloadedBundleForDirectUpdate(validDownload)

            XCTAssertEqual(replacementResult, .failedKeepingAppQueue)
            XCTAssertTrue(nextResolved)
            XCTAssertEqual(updater.getNextBundle()?.getId(), appReplacement.getId())
        }
    }

    private struct VersionFloorBundleFixture {
        let updater: StatsTrackingCapgoUpdater
        let belowFloor: BundleInfo
        let validA: BundleInfo
        let validB: BundleInfo
    }

    private func saveFixtureBundles(_ bundles: [BundleInfo], in updater: CapgoUpdater) throws {
        let dirs = try bundles.map { try updater.getBundleDirectory(id: $0.getId()) }
        addTeardownBlock {
            for (info, dir) in zip(bundles, dirs) {
                updater.saveBundleInfo(id: info.getId(), bundle: nil)
                try? FileManager.default.removeItem(at: dir)
            }
        }
        for (info, dir) in zip(bundles, dirs) {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try "<html>\(info.getVersionName())</html>".write(
                to: dir.appendingPathComponent("index.html"),
                atomically: true,
                encoding: .utf8
            )
            XCTAssertTrue(updater.saveBundleInfo(id: info.getId(), bundle: info))
        }
    }

    private func makeVersionFloorBundleFixture() throws -> VersionFloorBundleFixture {
        let updater = makeUpdater()
        updater.versionBuild = "2.0.0"
        updater.builtinMinimum = true
        let previousState = updater.captureResetState()
        let belowFloor = BundleInfo(id: UUID().uuidString, version: "1.9.9", status: .SUCCESS, downloaded: Date(), checksum: "old")
        let validA = BundleInfo(id: UUID().uuidString, version: "2.2.0", status: .SUCCESS, downloaded: Date(), checksum: "a")
        let validB = BundleInfo(id: UUID().uuidString, version: "2.3.0", status: .SUCCESS, downloaded: Date(), checksum: "b")
        try saveFixtureBundles([belowFloor, validA, validB], in: updater)
        addTeardownBlock {
            updater.restoreResetState(previousState)
        }
        return VersionFloorBundleFixture(updater: updater, belowFloor: belowFloor, validA: validA, validB: validB)
    }

    private func assertReloadRejectsBelowFloor(_ plugin: ReloadTrackingPlugin, callbackId: String) throws {
        var rejectionCodes: [String?] = []
        let rejectCall = try XCTUnwrap(CAPPluginCall(
            callbackId: callbackId,
            methodName: "reload",
            options: [:],
            success: { _, _ in XCTFail("Reload must reject below-floor bundle") },
            error: { error in rejectionCodes.append(error?.code) }
        ))
        plugin.reload(rejectCall)
        XCTAssertEqual(rejectionCodes, ["VERSION_BELOW_NATIVE"])
    }

    private func assertReloadSucceeds(_ plugin: ReloadTrackingPlugin, callbackId: String) throws {
        var resolved = false
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: callbackId,
            methodName: "reload",
            options: [:],
            success: { _, _ in resolved = true },
            error: { error in XCTFail("Reload must succeed, got: \(error?.message ?? "")") }
        ))
        plugin.reload(call)
        XCTAssertTrue(resolved)
    }

    private func assertNextSucceeds(_ plugin: ReloadTrackingPlugin, id: String, callbackId: String) throws {
        var resolved = false
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: callbackId,
            methodName: "next",
            options: ["id": id],
            success: { _, _ in resolved = true },
            error: { error in XCTFail("next(\(id)) must succeed, got: \(error?.message ?? "")") }
        ))
        plugin.next(call)
        XCTAssertTrue(resolved)
    }

    /// Snapshot restore discards preview-queued bundles, never revives a below-floor bundle cleared by reload,
    /// clears an ineligible below-floor snapshot, keeps an unchanged compatible snapshot, and restores an
    /// eligible snapshot emptied by reset.
    func testRestoreNextBundleSnapshotRespectsMutationsAndVersionFloor() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater

        // (A) Snapshot below-floor bundle, clear via reload(), then restore: stays cleared.
        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        XCTAssertTrue(updater.setNextBundle(next: fixture.belowFloor.getId()))
        let clearedSnapshot = updater.captureNextBundleId()
        XCTAssertEqual(clearedSnapshot, fixture.belowFloor.getId())

        try assertReloadRejectsBelowFloor(plugin, callbackId: "snapshot-reject-reload")
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        XCTAssertFalse(updater.restoreNextBundleSnapshot(previousNextBundleId: clearedSnapshot))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (B) Preview-queued validB over saved validA is discarded and validA is restored.
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        let validASnapshot = updater.captureNextBundleId()
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: validASnapshot))
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        // (C) Preview-queued validB with empty or absent snapshot is cleared.
        _ = updater.setNextBundle(next: Optional<String>.none)
        let emptySnapshot = updater.captureNextBundleId()
        XCTAssertNil(emptySnapshot)
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: emptySnapshot))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (D) Below-floor snapshot with no intervening mutation is cleared.
        XCTAssertTrue(updater.setNextBundle(next: fixture.belowFloor.getId()))
        let belowFloorSnapshot = updater.captureNextBundleId()
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: belowFloorSnapshot))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (E) Unchanged compatible snapshot stays queued.
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        let unchangedSnapshot = updater.captureNextBundleId()
        XCTAssertFalse(updater.restoreNextBundleSnapshot(previousNextBundleId: unchangedSnapshot))
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        // (F) reset() clearing the queue restores eligible validA.
        updater.prepareResetStateForTransition()
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: unchangedSnapshot))
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        // (G) Below-floor bundle rejected by reload() stays cleared even if builtinMinimum is later disabled.
        XCTAssertTrue(updater.setNextBundle(next: fixture.belowFloor.getId()))
        let rejectedSnapshot = updater.captureNextBundleId()
        try assertReloadRejectsBelowFloor(plugin, callbackId: "snapshot-reject-persist")
        updater.builtinMinimum = false
        XCTAssertFalse(updater.restoreNextBundleSnapshot(previousNextBundleId: rejectedSnapshot))
        updater.builtinMinimum = true
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (H) Pre-preview ERROR bundle is captured by raw ID and cleared on restore.
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.ERROR.storedValue)
        ))
        let erroredSnapshot = updater.captureNextBundleId()
        XCTAssertEqual(erroredSnapshot, fixture.validA.getId())
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: erroredSnapshot))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
    }

    /// Restoring a pre-preview snapshot normalizes non-current bundles to PENDING and emits setNext
    /// only when an eligible non-current bundle actually changes the queue slot.
    func testRestoreNextBundleSnapshotNormalizesPendingStatusAndEmitsSetNext() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        _ = try isolatePreviewDefaultsAndSnapshot()

        var setNextEvents: [String] = []
        updater.notifyListeners = { event, data in
            if event == "setNext",
               let bundle = data["bundle"] as? [String: Any],
               let id = bundle["id"] as? String {
                setNextEvents.append(id)
            }
        }

        // (a) Restoring a SUCCESS bundle over preview-queued validB resets status to PENDING and emits setNext.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.SUCCESS.storedValue)
        ))
        let snapshotA = updater.captureNextBundleId()
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        setNextEvents.removeAll()
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: snapshotA))
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        XCTAssertEqual(updater.getBundleInfo(id: fixture.validA.getId()).getStatus(), BundleStatus.PENDING.storedValue)
        XCTAssertEqual(setNextEvents, [fixture.validA.getId()])

        // (b) Unchanged slot whose status became SUCCESS during preview resets to PENDING without emitting setNext.
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.SUCCESS.storedValue)
        ))
        setNextEvents.removeAll()
        XCTAssertFalse(updater.restoreNextBundleSnapshot(previousNextBundleId: snapshotA))
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        XCTAssertEqual(updater.getBundleInfo(id: fixture.validA.getId()).getStatus(), BundleStatus.PENDING.storedValue)
        XCTAssertTrue(setNextEvents.isEmpty)

        // (c) Unchanged current running SUCCESS bundle is never demoted to PENDING and does not emit setNext.
        XCTAssertTrue(updater.set(id: fixture.validA.getId()))
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.SUCCESS.storedValue)
        ))
        UserDefaults.standard.set(fixture.validA.getId(), forKey: "nextVersion")
        setNextEvents.removeAll()
        XCTAssertFalse(updater.restoreNextBundleSnapshot(previousNextBundleId: snapshotA))
        XCTAssertEqual(updater.getBundleInfo(id: fixture.validA.getId()).getStatus(), BundleStatus.SUCCESS.storedValue)
        XCTAssertTrue(setNextEvents.isEmpty)

        // (d) Clearing an ineligible (below-floor) snapshot does not emit setNext.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        XCTAssertTrue(updater.setNextBundle(next: fixture.belowFloor.getId()))
        let belowFloorSnapshot = updater.captureNextBundleId()
        setNextEvents.removeAll()
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: belowFloorSnapshot))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        XCTAssertTrue(setNextEvents.isEmpty)

        // (e) Restoring builtin over preview-queued validB emits setNext even while builtin is current SUCCESS.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        UserDefaults.standard.set(BundleInfo.ID_BUILTIN, forKey: "nextVersion")
        let builtinSnapshot = updater.captureNextBundleId()
        XCTAssertEqual(builtinSnapshot, BundleInfo.ID_BUILTIN)
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        setNextEvents.removeAll()
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: builtinSnapshot))
        XCTAssertTrue(updater.getNextBundle()?.isBuiltin() ?? false)
        XCTAssertEqual(setNextEvents, [BundleInfo.ID_BUILTIN])

        // (f) Restoring current running SUCCESS bundle over preview-queued validB keeps SUCCESS and emits setNext.
        XCTAssertTrue(updater.set(id: fixture.validA.getId()))
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.SUCCESS.storedValue)
        ))
        UserDefaults.standard.set(fixture.validA.getId(), forKey: "nextVersion")
        let currentSuccessSnapshot = updater.captureNextBundleId()
        XCTAssertEqual(currentSuccessSnapshot, fixture.validA.getId())
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        setNextEvents.removeAll()
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: currentSuccessSnapshot))
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        XCTAssertEqual(updater.getBundleInfo(id: fixture.validA.getId()).getStatus(), BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(setNextEvents, [fixture.validA.getId()])
    }

    #if CAPGO_UPDATER_PREVIEW
    private func beginPreviewForTest(
        _ plugin: ReloadTrackingPlugin,
        updater: StatsTrackingCapgoUpdater,
        queuedBundleId: String?
    ) {
        plugin.previewSessionEnabled = false
        updater.previewSession = false
        _ = updater.setNextBundle(next: queuedBundleId)
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        plugin.activatePreviewSessionState()
    }

    /// Exercises real preview entry and exit paths for startup rejection, preview-queued discard,
    /// pre-activation live changes, ineligible snapshots, reset, and shake-menu switch.
    func testPreviewExitDoesNotReviveBelowFloorBundleClearedByReloadOrOverwriteQueuedReplacement() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        _ = try isolatePreviewDefaultsAndSnapshot()
        let validC = BundleInfo(id: UUID().uuidString, version: "2.4.0", status: .SUCCESS, downloaded: Date(), checksum: "c")
        try saveFixtureBundles([validC], in: updater)

        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        plugin.allowPreview = true
        plugin.allowResetTransitions = true

        // (A) Startup race: preview snapshots below-floor bundle before activation, reload() rejects and clears it,
        // then preview activates and exits without reviving it (even if builtinMinimum is later disabled).
        XCTAssertTrue(updater.setNextBundle(next: fixture.belowFloor.getId()))
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        try assertReloadRejectsBelowFloor(plugin, callbackId: "preview-startup-reject")
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        plugin.activatePreviewSessionState()
        updater.builtinMinimum = false
        plugin.clearPreviewSessionBecauseDisabled()
        updater.builtinMinimum = true
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (B) Preview next(validB) with validA saved is discarded on exit and live reload activates validA.
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        try assertNextSucceeds(plugin, id: fixture.validB.getId(), callbackId: "preview-next-b")
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        updater.previewSession = false
        try assertReloadSucceeds(plugin, callbackId: "live-reload-a")
        XCTAssertEqual(updater.getCurrentBundleId(), fixture.validA.getId())

        // (C) Preview next(validB) with empty queue is cleared on exit and live reload stays builtin.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: nil)
        try assertNextSucceeds(plugin, id: fixture.validB.getId(), callbackId: "preview-next-b-empty")
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        updater.previewSession = false
        try assertReloadSucceeds(plugin, callbackId: "live-reload-builtin")
        XCTAssertTrue(updater.getCurrentBundle().isBuiltin())

        // (D) Live next(validB) in startup window before activation survives preview next(validC).
        plugin.previewSessionEnabled = false
        updater.previewSession = false
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        try assertNextSucceeds(plugin, id: fixture.validB.getId(), callbackId: "live-next-b-pre-activation")
        plugin.activatePreviewSessionState()
        try assertNextSucceeds(plugin, id: validC.getId(), callbackId: "preview-next-c")
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validB.getId())

        // (E) Second activation while already active must not adopt preview-queued validB.
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        try assertNextSucceeds(plugin, id: fixture.validB.getId(), callbackId: "preview-switch-next-b")
        plugin.activatePreviewSessionState()
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        // (F) Below-floor and pre-preview ERROR snapshots are cleared on exit.
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.belowFloor.getId())
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.ERROR.storedValue)
        ))
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (G) reset() and shake-menu channel switch restore validA, while reset() after below-floor stays empty.
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.SUCCESS.storedValue)
        ))
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        XCTAssertTrue(plugin._reset(toLastSuccessful: false, usePendingBundle: false))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        XCTAssertTrue(plugin.queueDownloadedBundleFromShakeMenu(fixture.validB))
        XCTAssertTrue(plugin.activateAndReloadBundleFromShakeMenu(fixture.validB))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.belowFloor.getId())
        XCTAssertTrue(plugin._reset(toLastSuccessful: false, usePendingBundle: false))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
    }

    /// setPreview and setPreviewFromShakeMenu must capture the queue before reload so a next() call
    /// issued while the preview page loads cannot overwrite the live snapshot.
    func testSetPreviewAndShakeMenuIgnoreNextBundleQueuedDuringReload() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        _ = try isolatePreviewDefaultsAndSnapshot()
        let previewBundle = BundleInfo(id: UUID().uuidString, version: "2.5.0", status: .SUCCESS, downloaded: Date(), checksum: "p")
        try saveFixtureBundles([previewBundle], in: updater)

        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        plugin.allowPreview = true
        plugin.allowResetTransitions = true
        _ = plugin.recordPreviewBundle(previewBundle)

        let injectNextB: () -> Void = {
            plugin.onReloadCurrentBundle = {
                plugin.onReloadCurrentBundle = nil
                var resolved = false
                if let nextCall = CAPPluginCall(
                    callbackId: "preview-reload-next-b",
                    methodName: "next",
                    options: ["id": fixture.validB.getId()],
                    success: { _, _ in resolved = true },
                    error: { error in XCTFail("next(validB) must succeed, got: \(error?.message ?? "")") }
                ) {
                    plugin.next(nextCall)
                }
                XCTAssertTrue(resolved)
                return true
            }
        }

        let runSetPreview: (String, String?) throws -> Void = { callbackId, savedId in
            XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
            _ = updater.setNextBundle(next: savedId)
            updater.previewSession = false
            injectNextB()
            let done = self.expectation(description: callbackId)
            let call = try XCTUnwrap(CAPPluginCall(
                callbackId: callbackId,
                methodName: "setPreview",
                options: ["id": previewBundle.getId()],
                success: { _, _ in done.fulfill() },
                error: { error in
                    XCTFail("setPreview must succeed, got: \(error?.message ?? "")")
                    done.fulfill()
                }
            ))
            plugin.setPreview(call)
            self.wait(for: [done], timeout: 5)
            XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        }

        try runSetPreview("set-preview-saved-a", fixture.validA.getId())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        try runSetPreview("set-preview-empty", nil)
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        updater.previewSession = false
        injectNextB()
        XCTAssertTrue(plugin.setPreviewFromShakeMenu(id: previewBundle.getId()))
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        _ = updater.setNextBundle(next: Optional<String>.none)
        updater.previewSession = false
        injectNextB()
        XCTAssertTrue(plugin.setPreviewFromShakeMenu(id: previewBundle.getId()))
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
    }

    private func verifyThreeWayExitRace(
        callbackId: String,
        trigger: (ReloadTrackingPlugin, BundleInfo) throws -> Void
    ) throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        _ = try isolatePreviewDefaultsAndSnapshot()
        let previewBundle = BundleInfo(id: UUID().uuidString, version: "2.5.0", status: .SUCCESS, downloaded: Date(), checksum: "p")
        try saveFixtureBundles([previewBundle], in: updater)

        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        plugin.allowPreview = true
        plugin.allowResetTransitions = true
        _ = plugin.recordPreviewBundle(previewBundle)

        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        plugin.onReloadCurrentBundle = {
            plugin.onReloadCurrentBundle = nil
            XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
            XCTAssertFalse(plugin.previewSessionEnabled)
            XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
            XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
            XCTAssertEqual(
                UserDefaults.standard.string(forKey: "CapacitorUpdater.previewPreviousNextBundle"),
                fixture.validA.getId()
            )
            return true
        }

        try trigger(plugin, previewBundle)

        XCTAssertEqual(
            UserDefaults.standard.string(forKey: "CapacitorUpdater.previewPreviousNextBundle"),
            fixture.validA.getId()
        )
        plugin.activatePreviewSessionState()
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        updater.previewSession = false
        try assertReloadSucceeds(plugin, callbackId: "\(callbackId)-live-reload")
        XCTAssertEqual(updater.getCurrentBundleId(), fixture.validA.getId())
    }

    /// If an active preview session exits while setPreview or setPreviewFromShakeMenu is reloading,
    /// activation must recapture the queue instead of wiping a newer session's saved live queue.
    func testSetPreviewAndShakeMenuRecaptureQueueWhenActiveSessionExitsDuringReload() throws {
        try verifyThreeWayExitRace(callbackId: "set-preview-three-way-exit") { plugin, previewBundle in
            let done = self.expectation(description: "set-preview-three-way-exit")
            let call = try XCTUnwrap(CAPPluginCall(
                callbackId: "set-preview-three-way-exit",
                methodName: "setPreview",
                options: ["id": previewBundle.getId()],
                success: { _, _ in done.fulfill() },
                error: { error in
                    XCTFail("setPreview must succeed, got: \(error?.message ?? "")")
                    done.fulfill()
                }
            ))
            plugin.setPreview(call)
            self.wait(for: [done], timeout: 5)
        }

        try verifyThreeWayExitRace(callbackId: "shake-menu-three-way-exit") { plugin, previewBundle in
            XCTAssertTrue(plugin.setPreviewFromShakeMenu(id: previewBundle.getId()))
        }
    }

    /// Preview exit must emit setNext when restoring builtin over a preview-queued bundle
    /// and must release plugin.nextBundleLock before notifying listeners.
    func testPreviewExitEmitsSetNextForRestoredBuiltinOutsideNextBundleLock() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        _ = try isolatePreviewDefaultsAndSnapshot()

        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        plugin.allowPreview = true
        plugin.allowResetTransitions = true

        var setNextEvents: [String] = []
        var lockAvailableStates: [Bool] = []
        updater.notifyListeners = { event, data in
            guard event == "setNext",
                  let bundle = data["bundle"] as? [String: Any],
                  let id = bundle["id"] as? String else {
                return
            }
            let acquired = plugin.nextBundleLock.try()
            if acquired {
                plugin.nextBundleLock.unlock()
            }
            setNextEvents.append(id)
            lockAvailableStates.append(acquired)
        }

        // (1) leavePreviewSessionFromShakeMenu restores builtin over preview-queued validB.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: BundleInfo.ID_BUILTIN)
        try assertNextSucceeds(plugin, id: fixture.validB.getId(), callbackId: "preview-builtin-next-b")
        setNextEvents.removeAll()
        lockAvailableStates.removeAll()
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.getNextBundle()?.isBuiltin() ?? false)
        XCTAssertEqual(setNextEvents, [BundleInfo.ID_BUILTIN])
        XCTAssertEqual(lockAvailableStates, [true])

        // (2) clearPreviewSessionBecauseDisabled restores validA over preview-queued validB outside nextBundleLock.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        try assertNextSucceeds(plugin, id: fixture.validB.getId(), callbackId: "preview-disabled-next-b")
        setNextEvents.removeAll()
        lockAvailableStates.removeAll()
        plugin.clearPreviewSessionBecauseDisabled()
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        XCTAssertEqual(setNextEvents, [fixture.validA.getId()])
        XCTAssertEqual(lockAvailableStates, [true])
    }

    /// Overlapping preparePreviewFallbackIfNeeded() must neither clear nor overwrite an active
    /// session's saved next bundle ID when channel snapshot persistence fails or succeeds late.
    func testOverlappingPrepareFailureDoesNotClearActivePreviewSavedNextBundle() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        let snapshotFile = try isolatePreviewDefaultsAndSnapshot()
        let fileManager = FileManager.default
        let defaults = UserDefaults.standard

        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        plugin.allowPreview = true
        plugin.allowResetTransitions = true

        // (1) Session B's channel snapshot write fails after Session A activates: keep A's saved ID.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        let savedChannelSnapshotData = fileManager.fileExists(atPath: snapshotFile.path)
            ? try Data(contentsOf: snapshotFile)
            : nil
        defer {
            try? fileManager.removeItem(at: snapshotFile)
            if let savedChannelSnapshotData {
                try? savedChannelSnapshotData.write(to: snapshotFile, options: .atomic)
            }
        }
        updater.onSetPreviewFallback = {
            plugin.activatePreviewSessionState()
            try? fileManager.removeItem(at: snapshotFile)
            try? fileManager.createDirectory(at: snapshotFile, withIntermediateDirectories: true)
        }
        XCTAssertFalse(plugin.preparePreviewFallbackIfNeeded())
        XCTAssertEqual(
            defaults.string(forKey: "CapacitorUpdater.previewPreviousNextBundle"),
            fixture.validA.getId()
        )
        try? fileManager.removeItem(at: snapshotFile)
        if let savedChannelSnapshotData {
            try savedChannelSnapshotData.write(to: snapshotFile, options: .atomic)
        }
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        // (2) Session B overlaps Session A activation and succeeds: do not overwrite A's saved ID.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        updater.onSetPreviewFallback = {
            plugin.activatePreviewSessionState()
            XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        }
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        XCTAssertEqual(
            defaults.string(forKey: "CapacitorUpdater.previewPreviousNextBundle"),
            fixture.validA.getId()
        )
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        // (3) With no active session, failing channel snapshot write leaves no saved next bundle ID.
        plugin.previewSessionEnabled = false
        updater.previewSession = false
        defaults.removeObject(forKey: "CapacitorUpdater.previewPreviousNextBundle")
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        try? fileManager.removeItem(at: snapshotFile)
        try fileManager.createDirectory(at: snapshotFile, withIntermediateDirectories: true)
        XCTAssertFalse(plugin.preparePreviewFallbackIfNeeded())
        XCTAssertNil(defaults.string(forKey: "CapacitorUpdater.previewPreviousNextBundle"))
    }
    #endif

    /// Upgrading from a preview-enabled build to a stripped build must discard a preview-queued bundle
    /// and restore an eligible saved live bundle (or clear the queue when none or below-floor).
    func testLegacyPreviewCleanupDiscardsPreviewQueuedBundleAndRestoresSavedLiveBundle() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        _ = try isolatePreviewDefaultsAndSnapshot()
        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        let defaults = UserDefaults.standard

        var setNextEvents: [String] = []
        var lockAvailableStates: [Bool] = []
        updater.notifyListeners = { event, data in
            guard event == "setNext",
                  let bundle = data["bundle"] as? [String: Any],
                  let id = bundle["id"] as? String else {
                return
            }
            let acquired = plugin.nextBundleLock.try()
            if acquired {
                plugin.nextBundleLock.unlock()
            }
            setNextEvents.append(id)
            lockAvailableStates.append(acquired)
        }

        // (1) Eligible saved live bundle validA replaces preview-queued validB and session keys are removed.
        defaults.set(true, forKey: "CapacitorUpdater.previewSession")
        defaults.set(BundleInfo.ID_BUILTIN, forKey: "previewFallbackVersion")
        defaults.set(fixture.validA.getId(), forKey: "CapacitorUpdater.previewPreviousNextBundle")
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        setNextEvents.removeAll()
        lockAvailableStates.removeAll()
        plugin.cleanupLegacySessionIfNeeded()
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        XCTAssertEqual(setNextEvents, [fixture.validA.getId()])
        XCTAssertEqual(lockAvailableStates, [true])
        XCTAssertFalse(defaults.bool(forKey: "CapacitorUpdater.previewSession"))
        XCTAssertNil(defaults.string(forKey: "CapacitorUpdater.previewPreviousNextBundle"))

        // (2) Absent saved live bundle clears preview-queued validB.
        defaults.set(true, forKey: "CapacitorUpdater.previewSession")
        defaults.set(BundleInfo.ID_BUILTIN, forKey: "previewFallbackVersion")
        defaults.removeObject(forKey: "CapacitorUpdater.previewPreviousNextBundle")
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        plugin.cleanupLegacySessionIfNeeded()
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (3) Below-floor saved live bundle clears preview-queued validB without reviving the old bundle.
        defaults.set(true, forKey: "CapacitorUpdater.previewSession")
        defaults.set(BundleInfo.ID_BUILTIN, forKey: "previewFallbackVersion")
        defaults.set(fixture.belowFloor.getId(), forKey: "CapacitorUpdater.previewPreviousNextBundle")
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        plugin.cleanupLegacySessionIfNeeded()
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (4) Saved builtin bundle replaces preview-queued validB, emits setNext, and notifies outside nextBundleLock.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        defaults.set(true, forKey: "CapacitorUpdater.previewSession")
        defaults.set(BundleInfo.ID_BUILTIN, forKey: "previewFallbackVersion")
        defaults.set(BundleInfo.ID_BUILTIN, forKey: "CapacitorUpdater.previewPreviousNextBundle")
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        setNextEvents.removeAll()
        lockAvailableStates.removeAll()
        plugin.cleanupLegacySessionIfNeeded()
        XCTAssertTrue(updater.getNextBundle()?.isBuiltin() ?? false)
        XCTAssertEqual(setNextEvents, [BundleInfo.ID_BUILTIN])
        XCTAssertEqual(lockAvailableStates, [true])
    }
}
