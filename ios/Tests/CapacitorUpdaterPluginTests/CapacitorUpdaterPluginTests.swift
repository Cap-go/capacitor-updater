import XCTest
@testable import CapacitorUpdaterPlugin
import Capacitor

private let channelSelfTestURLString = "https://example.com/channel"

private func channelSelfTestURL() throws -> URL {
    try XCTUnwrap(URL(string: channelSelfTestURLString))
}

private func persistDefaultChannelTestUpdater(defaultChannel: String) -> ChannelRequestCapgoUpdater {
    let updater = ChannelRequestCapgoUpdater()
    updater.setLogger(Logger(withTag: "TestLogger"))
    updater.defaultChannel = defaultChannel
    return updater
}

private class TestableCapacitorUpdaterPlugin: CapacitorUpdaterPlugin {
    var channelStateURLForTesting: URL?
    var channelSnapshotURLForTesting: URL?
    override func defaultChannelStateFile() -> URL? {
        channelStateURLForTesting ?? super.defaultChannelStateFile()
    }
    override func defaultChannelPreviewSnapshotFile() -> URL? {
        channelSnapshotURLForTesting ?? super.defaultChannelPreviewSnapshotFile()
    }

    private(set) var notifiedEventNames: [String] = []
    private(set) var notifiedEventPayloads: [String: [String: Any]] = [:]
    private(set) var notifiedEventRetainValues: [String: Bool] = [:]
    private(set) var notifiedEvents: [(name: String, data: [String: Any]?, retain: Bool)] = []
    private(set) var retainedNamedEventStore: [String: [String: Any]] = [:]
    var onNotifyListeners: ((String, [String: Any]?) -> Void)?

    override func notifyListeners(_ eventName: String, data: [String: Any]?, retainUntilConsumed retain: Bool) {
        notifiedEventNames.append(eventName)
        notifiedEvents.append((name: eventName, data: data, retain: retain))
        notifiedEventRetainValues[eventName] = retain
        if let data {
            notifiedEventPayloads[eventName] = data
            if retain {
                retainedNamedEventStore[eventName] = data
            }
        }
        if eventName == CapacitorUpdaterPlugin.updaterEvent, retain, let data {
            if retainedEventArguments == nil {
                retainedEventArguments = NSMutableDictionary()
            }
            let existing = CapacitorUpdaterPlugin.retainedUpdaterEventPayloads(
                from: retainedEventArguments?.object(forKey: Self.updaterEvent) as Any
            ) ?? []
            var updated = existing
            updated.append(data)
            retainedEventArguments?.setObject(
                NSMutableArray(array: updated),
                forKey: Self.updaterEvent as NSString
            )
        }
        onNotifyListeners?(eventName, data)
    }

    override func endBackGroundTask(forCheckGeneration generation: UInt64? = nil) {
        // Intentionally blank: tests avoid touching UIApplication background-task APIs.
    }

    override func beginDownloadBackgroundTask(forCheckGeneration generation: UInt64) {
        // Intentionally blank: tests avoid touching UIApplication background-task APIs.
    }

    override func runBackgroundDownloadWork(_ work: @escaping () -> Void) {
        work()
    }

    override func runGetLatestWork(_ work: @escaping () -> Void) {
        work()
    }

    override func sendReadyToJs(current: BundleInfo, msg: String) {
        // Intentionally blank: tests assert native state transitions without JS bridge side effects.
    }
}

private final class RealSendReadyCapacitorUpdaterPlugin: CapacitorUpdaterPlugin {
    private let eventLock = NSLock()
    private var _notifiedEventNames: [String] = []
    private var _notifiedEventPayloads: [String: [String: Any]] = [:]
    var onAppReady: (() -> Void)?
    private var _appReadyNotifiedAt: Date?
    private var _appReadyNotifiedOnMainThread: Bool?
    private var _appReadyRetainUntilConsumed: Bool?

    var appReadyNotifiedOnMainThread: Bool? {
        eventLock.lock()
        defer { eventLock.unlock() }
        return _appReadyNotifiedOnMainThread
    }

    var appReadyRetainUntilConsumed: Bool? {
        eventLock.lock()
        defer { eventLock.unlock() }
        return _appReadyRetainUntilConsumed
    }

    var appReadyNotifiedAt: Date? {
        eventLock.lock()
        defer { eventLock.unlock() }
        return _appReadyNotifiedAt
    }

    var notifiedEventNames: [String] {
        eventLock.lock()
        defer { eventLock.unlock() }
        return _notifiedEventNames
    }

    var notifiedEventPayloads: [String: [String: Any]] {
        eventLock.lock()
        defer { eventLock.unlock() }
        return _notifiedEventPayloads
    }

    override func notifyListeners(_ eventName: String, data: [String: Any]?, retainUntilConsumed retain: Bool) {
        eventLock.lock()
        _notifiedEventNames.append(eventName)
        if eventName == "appReady" {
            _appReadyNotifiedAt = Date()
            _appReadyNotifiedOnMainThread = Thread.isMainThread
            _appReadyRetainUntilConsumed = retain
        }
        if let data {
            _notifiedEventPayloads[eventName] = data
        }
        eventLock.unlock()
        if eventName == "appReady" {
            onAppReady?()
        }
    }

    override func endBackGroundTask(forCheckGeneration generation: UInt64? = nil) {
        // Intentionally blank: tests avoid touching UIApplication background-task APIs.
    }

    override func beginDownloadBackgroundTask(forCheckGeneration generation: UInt64) {
        // Intentionally blank: tests avoid touching UIApplication background-task APIs.
    }
}

private class FreshDownloadCapgoUpdater: CapgoUpdater {
    var currentBundleValue: BundleInfo!
    var latestResponse = AppVersion()
    var existingBundleValue: BundleInfo?
    var downloadedBundleValue: BundleInfo?
    var builtinBundleValue = BundleInfo(
        id: BundleInfo.ID_BUILTIN,
        version: "builtin",
        status: .SUCCESS,
        downloaded: BundleInfo.DOWNLOADED_BUILTIN,
        checksum: "builtin"
    )
    var onDownloadStart: (() -> Void)?
    var onGetLatest: (() -> Void)?
    var downloadCalls = 0
    var deleteCalls = 0
    var lastDeletedId: String?
    var setNextBundleCalls = 0
    var lastStatsVersionName: String?
    var lastStatsMetadata: [String: String]?
    var lastSetNextBundleId: String?
    var nextBundleValue: BundleInfo?
    var setNextBundleSucceeds = true
    var sentStatsActions: [String] = []

    override func getLatest(url: URL, channel: String?, appIdOverride: String? = nil) -> AppVersion {
        let responseAtEntry = latestResponse
        onGetLatest?()
        return responseAtEntry
    }

    override func getCurrentBundle() -> BundleInfo {
        currentBundleValue
    }

    override func getBundleInfoByVersionName(version: String) -> BundleInfo? {
        guard existingBundleValue?.getVersionName() == version else {
            return nil
        }
        return existingBundleValue
    }

    /// Bundles listed after `existingBundleValue` when every same-version entry is requested.
    var additionalVersionBundles: [BundleInfo] = []

    override func getBundleInfosByVersionName(version: String) -> [BundleInfo] {
        ([existingBundleValue].compactMap { $0 } + additionalVersionBundles)
            .filter { $0.getVersionName() == version }
    }

    /// Stored records returned by getBundleInfo(id:) instead of the current bundle, e.g. a bundle marked ERROR.
    var storedBundleInfoOverrides: [String: BundleInfo] = [:]

    override func getBundleInfo(id: String?) -> BundleInfo {
        if id == BundleInfo.ID_BUILTIN {
            return builtinBundleValue
        }
        if let id, let override = storedBundleInfoOverrides[id] {
            return override
        }
        if let id, let existingBundleValue, existingBundleValue.getId() == id {
            return existingBundleValue
        }
        if let id, let downloadedBundleValue, downloadedBundleValue.getId() == id {
            return downloadedBundleValue
        }
        return currentBundleValue
    }

    override func hasStoredDownloadedBundle(id: String) -> Bool {
        if id == BundleInfo.ID_BUILTIN {
            return true
        }
        let stored = self.getBundleInfo(id: id)
        if stored.isErrorStatus() || stored.isDeleted() || stored.isDeleting() {
            return false
        }
        if storedBundleInfoOverrides[id] != nil {
            return self.canSet(bundle: stored)
        }
        if let existingBundleValue, existingBundleValue.getId() == id {
            return self.canSet(bundle: existingBundleValue)
        }
        if let downloadedBundleValue, downloadedBundleValue.getId() == id {
            return self.canSet(bundle: downloadedBundleValue)
        }
        return super.hasStoredDownloadedBundle(id: id)
    }

    override func downloadVerifiedWithTransferHook(
        url _: URL,
        version _: String,
        sessionKey _: String,
        expectedChecksum _: String,
        link _: String?,
        comment _: String?,
        beforeTransfer: (() throws -> Void)?
    ) throws -> BundleInfo {
        try beforeTransfer?()
        downloadCalls += 1
        onDownloadStart?()
        if let downloadedBundleValue {
            return downloadedBundleValue
        }
        throw NSError(domain: "CapacitorUpdaterPluginTests", code: 1)
    }

    override func delete(id: String, removeInfo _: Bool) -> Bool {
        deleteCalls += 1
        lastDeletedId = id
        if existingBundleValue?.getId() == id {
            existingBundleValue = nil
        }
        return true
    }

    override func canSet(bundle: BundleInfo) -> Bool {
        if let existingBundleValue, existingBundleValue.getId() == bundle.getId() {
            return existingBundleValue.getStatus() == BundleStatus.PENDING.storedValue
        }
        if let downloadedBundleValue, downloadedBundleValue.getId() == bundle.getId() {
            return downloadedBundleValue.getStatus() == BundleStatus.PENDING.storedValue
        }
        return super.canSet(bundle: bundle)
    }

    override func isBundleOnDisk(id: String) -> Bool {
        if let existingBundleValue, existingBundleValue.getId() == id {
            return self.canSet(bundle: existingBundleValue)
        }
        if let downloadedBundleValue, downloadedBundleValue.getId() == id {
            return self.canSet(bundle: downloadedBundleValue)
        }
        return super.isBundleOnDisk(id: id)
    }

    override func getNextBundle() -> BundleInfo? {
        nextBundleValue
    }

    override func setNextBundle(next: String?) -> Bool {
        setNextBundleCalls += 1
        lastSetNextBundleId = next
        guard setNextBundleSucceeds else { return false }
        if next == nil {
            nextBundleValue = nil
        } else if next == BundleInfo.ID_BUILTIN {
            nextBundleValue = builtinBundleValue
        } else if let existingBundleValue, existingBundleValue.getId() == next {
            nextBundleValue = existingBundleValue
        } else if let downloadedBundleValue, downloadedBundleValue.getId() == next {
            nextBundleValue = downloadedBundleValue
        } else if let next, let override = storedBundleInfoOverrides[next] {
            nextBundleValue = override
        }
        return true
    }

    @discardableResult
    override func sendStats(
        action: String,
        versionName: String? = nil,
        oldVersionName: String? = "",
        appIdOverride: String? = nil
    ) -> Bool {
        sentStatsActions.append(action)
        return true
    }

    @discardableResult
    override func sendStats(action: String, versionName: String?, oldVersionName: String?, metadata: [String: String]) -> Bool {
        sentStatsActions.append(action)
        lastStatsVersionName = versionName
        lastStatsMetadata = metadata
        return true
    }

    #if CAPGO_UPDATER_PREVIEW
    var previewFallbackId: String?

    override func setPreviewFallbackBundle(fallback: String?) -> Bool {
        previewFallbackId = fallback
        return true
    }
    #endif
}

private final class SplashTimeoutCapgoUpdater: FreshDownloadCapgoUpdater {
    var stagePendingReloadCalls = 0
    private var queuedBundle: BundleInfo?

    override func getNextBundle() -> BundleInfo? {
        queuedBundle
    }

    override func setNextBundle(next: String?) -> Bool {
        guard super.setNextBundle(next: next) else {
            return false
        }
        guard let next else {
            queuedBundle = nil
            return true
        }
        let bundles = [existingBundleValue, downloadedBundleValue, builtinBundleValue].compactMap { $0 }
        guard let bundle = bundles.first(where: { $0.getId() == next }) else {
            return false
        }
        queuedBundle = bundle
        return true
    }

    /// Fixture-only active bundle path. Production persists the active path and the queue (NEXT_VERSION) and
    /// reset-state capture/restore read and write both; this fixture models that in memory so tests never
    /// leave fixture state in the shared UserDefaults.
    private static let fixturePathPrefix = "fixture-bundle/"
    private var fixtureFallbackBundleId = BundleInfo.ID_BUILTIN
    /// Every bundle the fixture has had active, so a restored path can resolve the initial bundle too.
    private var knownActiveBundles: [String: BundleInfo] = [:]

    private func activate(_ bundle: BundleInfo) {
        knownActiveBundles[currentBundleValue.getId()] = currentBundleValue
        knownActiveBundles[bundle.getId()] = bundle
        currentBundleValue = bundle
    }

    override func captureResetState() -> ResetState {
        knownActiveBundles[currentBundleValue.getId()] = currentBundleValue
        return ResetState(
            currentBundlePath: Self.fixturePathPrefix + currentBundleValue.getId(),
            fallbackBundleId: fixtureFallbackBundleId,
            nextBundleId: queuedBundle?.getId()
        )
    }

    override func restoreResetState(_ state: ResetState) {
        let bundles = [existingBundleValue, downloadedBundleValue, builtinBundleValue, currentBundleValue].compactMap { $0 }
        if state.currentBundlePath.hasPrefix(Self.fixturePathPrefix) {
            let activeId = String(state.currentBundlePath.dropFirst(Self.fixturePathPrefix.count))
            if let active = knownActiveBundles[activeId] ?? bundles.first(where: { $0.getId() == activeId }) {
                currentBundleValue = active
            }
        }
        fixtureFallbackBundleId = state.fallbackBundleId
        queuedBundle = state.nextBundleId.flatMap { id in bundles.first(where: { $0.getId() == id }) }
    }

    override func prepareResetStateForTransition() {
        // Production clears the active path, fallback and queue and activates the builtin bundle.
        activate(builtinBundleValue)
        fixtureFallbackBundleId = BundleInfo.ID_BUILTIN
        queuedBundle = nil
    }

    override func set(bundle: BundleInfo) -> Bool {
        activate(bundle)
        return true
    }

    override func stagePendingReload(bundle: BundleInfo) -> Bool {
        stagePendingReloadCalls += 1
        // Production staging points the current bundle at the new one; finalization only sends stats.
        activate(bundle)
        return true
    }

    override func finalizePendingReload(bundle: BundleInfo, previousBundleName: String) {}
}

private final class ManualNextInterleavingPlugin: CapacitorUpdaterPlugin {
    var afterSelection: ((ManualNextInterleavingPlugin) -> Void)?

    override func queueSelectedBundle(id: String) -> UInt64? {
        let generation = super.queueSelectedBundle(id: id)
        afterSelection?(self)
        return generation
    }

    override func _reload() -> Bool { true }
}

private final class SplashTimeoutCapacitorUpdaterPlugin: TestableCapacitorUpdaterPlugin {
    var reloadCalls = 0
    var resetCalls = 0

    override func beginDownloadBackgroundTask(forCheckGeneration generation: UInt64) {}
    override func checkAppReady() {}

    var onReload: (() -> Void)?
    /// Result of the n-th `_reload()` call (1-based); nil means success.
    var reloadResult: ((Int) -> Bool)?

    override func _reload() -> Bool {
        reloadCalls += 1
        let call = reloadCalls
        onReload?()
        return reloadResult?(call) ?? true
    }

    override func _reset(toLastSuccessful: Bool, usePendingBundle: Bool) -> Bool {
        resetCalls += 1
        return true
    }
}

private class HealthStatsCapgoUpdater: CapgoUpdater {
    var currentBundleValue = BundleInfo(
        id: "current-id",
        version: "1.0.0",
        status: .SUCCESS,
        downloaded: Date(),
        checksum: "abc123"
    )
    var sentStatsActions: [String] = []
    var sentStatsMetadata: [[String: String]?] = []

    func statCount(_ action: String) -> Int {
        sentStatsActions.filter { $0 == action }.count
    }
    var lastStatsVersionName: String?
    var lastStatsOldVersionName: String?
    var lastStatsMetadata: [String: String]?
    var acknowledgeStats = true

    override func getCurrentBundle() -> BundleInfo {
        currentBundleValue
    }

    var sentStatsAppIdOverrides: [String?] = []
    var rejectedVersions: [String?] = []

    @discardableResult
    override func sendStats(
        action: String,
        versionName: String? = nil,
        oldVersionName: String? = "",
        appIdOverride: String? = nil
    ) -> Bool {
        sentStatsActions.append(action)
        sentStatsMetadata.append(nil)
        lastStatsVersionName = versionName
        lastStatsOldVersionName = oldVersionName
        lastStatsMetadata = nil
        sentStatsAppIdOverrides.append(appIdOverride)
        if action == "version_below_native" {
            rejectedVersions.append(versionName)
        }
        return true
    }

    @discardableResult
    override func sendStats(action: String, versionName: String?, oldVersionName: String?, metadata: [String: String]) -> Bool {
        sentStatsActions.append(action)
        sentStatsMetadata.append(metadata)
        lastStatsVersionName = versionName
        lastStatsOldVersionName = oldVersionName
        lastStatsMetadata = metadata
        return true
    }

    @discardableResult
    override func sendStats(action: String, versionName: String?, oldVersionName: String?, metadata: [String: String], onSent: @escaping () -> Void) -> Bool {
        let queued = sendStats(action: action, versionName: versionName, oldVersionName: oldVersionName, metadata: metadata)
        if acknowledgeStats {
            onSent()
        }
        return queued
    }
}

private final class ResettingHealthStatsCapgoUpdater: HealthStatsCapgoUpdater {
    private let builtinBundle = BundleInfo(
        id: BundleInfo.ID_BUILTIN,
        version: "builtin",
        status: .SUCCESS,
        downloaded: BundleInfo.DOWNLOADED_BUILTIN,
        checksum: "builtin"
    )

    private(set) var autoResetCallCount = 0
    private(set) var resetCallCount = 0

    override func autoReset() {
        // Keep the OTA fixture active: only the native-build reset may switch to builtin,
        // so the test fails if app_launch_start is reported before that reset.
        autoResetCallCount += 1
    }

    override func reset(isInternal _: Bool) {
        resetCallCount += 1
        currentBundleValue = builtinBundle
    }
}

private final class ChannelRequestCapgoUpdater: CapgoUpdater {
    var requestResult: CapgoUpdater.RequestResult!

    override func performRequest(_ request: URLRequest, label: String) -> CapgoUpdater.RequestResult {
        requestResult
    }
}

private final class BundleRestoreTestCapgoUpdater: CapgoUpdater {
    var existingBundleIds = Set<String>()

    override func bundleExists(id: String) -> Bool {
        self.existingBundleIds.contains(id)
    }
}

private final class ResetTrackingCapgoUpdater: CapgoUpdater {
    var currentBundleValue = BundleInfo(
        id: "current-id",
        version: "1.0.0",
        status: .SUCCESS,
        downloaded: Date(),
        checksum: "abc123"
    )
    var fallbackBundleValue = BundleInfo(
        id: BundleInfo.ID_BUILTIN,
        version: "builtin",
        status: .SUCCESS,
        downloaded: BundleInfo.DOWNLOADED_BUILTIN,
        checksum: "builtin"
    )
    var nextBundleValue: BundleInfo?
    var previewFallbackBundleValue: BundleInfo?
    var stagedPreviewFallbackBundle: BundleInfo?
    var resetCalled = false
    var resetIsInternal = false
    var prepareResetStateForTransitionCalled = false
    var prepareResetStateForTransitionCalls = 0
    var finalizeResetTransitionCalled = false
    var finalizeResetTransitionCalls = 0
    var finalizeResetTransitionPreviousBundleName: String?
    var finalizeResetTransitionIsInternal = true
    var canSetResult = true
    var setResult = true
    var canSetCalls = 0
    var setCalls = 0
    var listedBundles: [BundleInfo] = []
    var stagePendingReloadResult = true
    var stagePendingReloadCalls = 0
    var stagePreviewFallbackReloadResult = true
    var stagePreviewFallbackReloadCalls = 0
    var finalizePendingReloadCalls = 0
    var finalizedPendingReloadBundle: BundleInfo?
    var finalizePendingReloadPreviousBundleName: String?
    var setPreviewFallbackBundleCalls = 0
    var lastPreviewFallbackBundle: String?
    var restoreResetStateCalls = 0
    var lastSetNextBundleId: String?
    let capturedState = ResetState(
        currentBundlePath: "/stored/current",
        fallbackBundleId: "fallback-id",
        nextBundleId: "next-id"
    )
    var restoredState: ResetState?

    override func getCurrentBundle() -> BundleInfo {
        currentBundleValue
    }

    override func getCurrentBundleId() -> String {
        currentBundleValue.getId()
    }

    override func getFallbackBundle() -> BundleInfo {
        fallbackBundleValue
    }

    override func getNextBundle() -> BundleInfo? {
        nextBundleValue
    }

    override func list(raw _: Bool = false) -> [BundleInfo] {
        listedBundles
    }

    #if CAPGO_UPDATER_PREVIEW
    override func getPreviewFallbackBundle() -> BundleInfo? {
        previewFallbackBundleValue
    }
    #endif

    override func getBundleInfo(id: String?) -> BundleInfo {
        if id == BundleInfo.ID_BUILTIN {
            return BundleInfo(
                id: BundleInfo.ID_BUILTIN,
                version: "builtin",
                status: .SUCCESS,
                downloaded: BundleInfo.DOWNLOADED_BUILTIN,
                checksum: "builtin"
            )
        }
        if id == currentBundleValue.getId() {
            return currentBundleValue
        }
        if id == fallbackBundleValue.getId() {
            return fallbackBundleValue
        }
        if let previewFallbackBundleValue, id == previewFallbackBundleValue.getId() {
            return previewFallbackBundleValue
        }
        if let id,
           let match = listedBundles.first(where: { $0.getId() == id }) {
            return match
        }
        return BundleInfo(id: id ?? "missing-id", version: id ?? "missing", status: .PENDING, downloaded: Date(), checksum: "")
    }

    override func canSet(bundle: BundleInfo) -> Bool {
        canSetCalls += 1
        return canSetResult
    }

    override func captureResetState() -> ResetState {
        capturedState
    }

    override func restoreResetState(_ state: ResetState) {
        restoreResetStateCalls += 1
        restoredState = state
    }

    override func set(bundle: BundleInfo) -> Bool {
        setCalls += 1
        return setResult
    }

    override func setNextBundle(next: String?) -> Bool {
        lastSetNextBundleId = next
        return true
    }

    override func stagePendingReload(bundle: BundleInfo) -> Bool {
        stagePendingReloadCalls += 1
        return stagePendingReloadResult
    }

    override func stageBundleActivation(id: String) -> Bool {
        stagePendingReloadCalls += 1
        guard stagePendingReloadResult else {
            return false
        }
        if let nextBundleValue, nextBundleValue.getId() == id {
            self.nextBundleValue = nextBundleValue.setStatus(status: BundleStatus.PENDING.storedValue)
        }
        if let listed = listedBundles.first(where: { $0.getId() == id }) {
            currentBundleValue = listed.setStatus(status: BundleStatus.PENDING.storedValue)
        } else if let nextBundleValue, nextBundleValue.getId() == id {
            currentBundleValue = nextBundleValue
        }
        return true
    }

    #if CAPGO_UPDATER_PREVIEW
    override func stagePreviewFallbackReload(bundle: BundleInfo) -> Bool {
        stagePreviewFallbackReloadCalls += 1
        stagedPreviewFallbackBundle = bundle
        return stagePreviewFallbackReloadResult
    }

    override func setPreviewFallbackBundle(fallback: String?) -> Bool {
        setPreviewFallbackBundleCalls += 1
        lastPreviewFallbackBundle = fallback
        if let fallback {
            previewFallbackBundleValue = getBundleInfo(id: fallback)
        } else {
            previewFallbackBundleValue = nil
        }
        return true
    }
    #endif

    override func delete(id _: String, removeInfo _: Bool) -> Bool {
        true
    }

    override func finalizePendingReload(bundle: BundleInfo, previousBundleName: String) {
        finalizePendingReloadCalls += 1
        finalizedPendingReloadBundle = bundle
        finalizePendingReloadPreviousBundleName = previousBundleName
    }

    override func reset(isInternal: Bool) {
        resetCalled = true
        resetIsInternal = isInternal
    }

    override func prepareResetStateForTransition() {
        prepareResetStateForTransitionCalled = true
        prepareResetStateForTransitionCalls += 1
    }

    override func finalizeResetTransition(previousBundleName: String, isInternal: Bool) {
        finalizeResetTransitionCalled = true
        finalizeResetTransitionCalls += 1
        finalizeResetTransitionPreviousBundleName = previousBundleName
        finalizeResetTransitionIsInternal = isInternal
    }
}

private class ResetTestableCapacitorUpdaterPlugin: TestableCapacitorUpdaterPlugin {
    override func canPerformResetTransition() -> Bool {
        true
    }

    override func _reload() -> Bool {
        true
    }

    override func reloadWithoutWaitingForAppReady() -> Bool {
        true
    }
}

private final class ReloadBypassCapacitorUpdaterPlugin: TestableCapacitorUpdaterPlugin {
    override func _reload() -> Bool {
        true
    }

    override func reloadWithoutWaitingForAppReady() -> Bool {
        true
    }
}

private final class ReloadFailureCapacitorUpdaterPlugin: TestableCapacitorUpdaterPlugin {
    var restoreLiveBundleStateAfterFailedReloadCalls = 0

    override func canPerformResetTransition() -> Bool {
        true
    }

    override func _reload() -> Bool {
        false
    }

    override func reloadWithoutWaitingForAppReady() -> Bool {
        false
    }

    override func restoreLiveBundleStateAfterFailedReload() {
        restoreLiveBundleStateAfterFailedReloadCalls += 1
    }
}

private final class SupersedingResetCapacitorUpdaterPlugin: ResetTestableCapacitorUpdaterPlugin {
    override func _reload() -> Bool {
        self.bumpActiveBundleGenerationForTesting()
        return true
    }
}

private final class SupersedingReloadFailureCapacitorUpdaterPlugin: ResetTestableCapacitorUpdaterPlugin {
    override func _reload() -> Bool {
        self.bumpActiveBundleGenerationForTesting()
        return false
    }
}

private final class SequenceReloadCapacitorUpdaterPlugin: TestableCapacitorUpdaterPlugin {
    var reloadResults = [false]
    private var reloadCallCount = 0
    var restoreLiveBundleStateAfterFailedReloadCalls = 0

    override func canPerformResetTransition() -> Bool {
        true
    }

    override func _reload() -> Bool {
        let resultIndex = min(reloadCallCount, reloadResults.count - 1)
        reloadCallCount += 1
        return reloadResults[resultIndex]
    }

    override func restoreLiveBundleStateAfterFailedReload() {
        restoreLiveBundleStateAfterFailedReloadCalls += 1
    }
}

private final class PendingReloadFinalizeCapgoUpdater: CapgoUpdater {
    var bundleInfos: [String: BundleInfo] = [:]
    var lastStatsAction: String?
    var lastStatsVersionName: String?
    var lastStatsOldVersionName: String?

    override func getBundleInfo(id: String?) -> BundleInfo {
        bundleInfos[id!]!
    }

    override func saveBundleInfo(id: String, bundle: BundleInfo?) -> Bool {
        bundleInfos[id] = bundle
        return true
    }

    @discardableResult
    override func sendStats(
        action: String,
        versionName: String? = nil,
        oldVersionName: String? = "",
        appIdOverride: String? = nil
    ) -> Bool {
        lastStatsAction = action
        lastStatsVersionName = versionName
        lastStatsOldVersionName = oldVersionName
        return true
    }
}

class CapacitorUpdaterTests: XCTestCase {

    var plugin: CapacitorUpdaterPlugin!
    var implementation: CapgoUpdater!
    private let delayPreferencesKey = DelayUpdateUtils.DELAY_CONDITION_PREFERENCES
    private let backgroundTimestampKey = DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY
    private let onlyDownloadChecksum = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    override func setUp() {
        super.setUp()
        CryptoCipher.setLogger(Logger(withTag: "CapacitorUpdaterTests", options: Logger.Options(level: .silent)))
        plugin = TestableCapacitorUpdaterPlugin()
        implementation = CapgoUpdater()
        // Retry budgets persist in UserDefaults until a successful install; start every test from a clean one.
        resetRetryState()
    }

    override func tearDown() {
        resetRetryState()
        plugin = nil
        implementation = nil
        super.tearDown()
    }

    private func resetRetryState() {
        for version in ["1.0.0", "2.0.0", "3.0.0"] {
            implementation?.resetIncompleteDownloadRetryCount(version: version)
        }
    }

    private func makeOnlyDownloadBundle(
        id: String = "downloaded-id",
        version: String = "2.0.0",
        status: BundleStatus = .PENDING,
        checksum: String? = nil
    ) -> BundleInfo {
        BundleInfo(
            id: id,
            version: version,
            status: status,
            downloaded: Date(),
            checksum: checksum ?? onlyDownloadChecksum
        )
    }

    private func makeOnlyDownloadLatest() -> AppVersion {
        let latest = AppVersion()
        latest.version = "2.0.0"
        latest.url = "https://example.com/update.zip"
        latest.checksum = onlyDownloadChecksum
        return latest
    }

    private func makeOnlyDownloadPlugin(
        current: BundleInfo? = nil,
        existing: BundleInfo? = nil,
        downloaded: BundleInfo? = nil
    ) -> (TestableCapacitorUpdaterPlugin, FreshDownloadCapgoUpdater) {
        let freshDownloadImplementation = FreshDownloadCapgoUpdater()
        freshDownloadImplementation.currentBundleValue = current ?? makeOnlyDownloadBundle(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            checksum: "abc123"
        )
        freshDownloadImplementation.latestResponse = makeOnlyDownloadLatest()
        freshDownloadImplementation.existingBundleValue = existing
        freshDownloadImplementation.downloadedBundleValue = downloaded

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = freshDownloadImplementation
        testPlugin.setAutoUpdateModeForTesting("onlyDownload")
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        CryptoCipher.setLogger(Logger(withTag: "TestLogger"))

        return (testPlugin, freshDownloadImplementation)
    }

    private func makeAtBackgroundPlugin(
        existing: BundleInfo? = nil,
        downloaded: BundleInfo? = nil,
        implementation: FreshDownloadCapgoUpdater = FreshDownloadCapgoUpdater()
    ) -> (TestableCapacitorUpdaterPlugin, FreshDownloadCapgoUpdater) {
        implementation.currentBundleValue = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )
        implementation.latestResponse = makeOnlyDownloadLatest()
        implementation.existingBundleValue = existing
        implementation.downloadedBundleValue = downloaded

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = implementation
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        CryptoCipher.setLogger(Logger(withTag: "TestLogger"))

        return (testPlugin, implementation)
    }

    private func assertOnlyDownloadLeavesUpdateManual(
        plugin testPlugin: TestableCapacitorUpdaterPlugin,
        implementation freshDownloadImplementation: FreshDownloadCapgoUpdater
    ) {
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("updateAvailable"))
        XCTAssertEqual(testPlugin.notifiedEventRetainValues["updateAvailable"], true)
        XCTAssertFalse(testPlugin.notifiedEventNames.contains("noNeedUpdate"))
        XCTAssertEqual(freshDownloadImplementation.setNextBundleCalls, 0)
        XCTAssertNil(freshDownloadImplementation.lastSetNextBundleId)
    }

    private func makeDelayUpdateUtils() throws -> DelayUpdateUtils {
        let logger = Logger(withTag: "TestLogger")
        let version = try CapgoSemanticVersion("1.0.0")
        return DelayUpdateUtils(currentVersionNative: version, logger: logger)
    }

    private let delayConditionModeKey = DelayUpdateUtils.DELAY_CONDITION_MODE_PREFERENCES

    private func clearDelayStorage() {
        UserDefaults.standard.removeObject(forKey: delayPreferencesKey)
        UserDefaults.standard.removeObject(forKey: delayConditionModeKey)
        UserDefaults.standard.removeObject(forKey: backgroundTimestampKey)
    }

    func testShouldReportUncleanForegroundExitOnlyOnce() {
        XCTAssertTrue(AppHealthTracker.shouldReportUncleanForegroundExit(
            previousSessionId: "session-1",
            lastReportedSessionId: nil,
            wasForeground: true
        ))
        XCTAssertFalse(AppHealthTracker.shouldReportUncleanForegroundExit(
            previousSessionId: "session-1",
            lastReportedSessionId: "session-1",
            wasForeground: true
        ))
        XCTAssertFalse(AppHealthTracker.shouldReportUncleanForegroundExit(
            previousSessionId: "session-2",
            lastReportedSessionId: nil,
            wasForeground: false
        ))
        XCTAssertFalse(AppHealthTracker.shouldReportUncleanForegroundExit(
            previousSessionId: "",
            lastReportedSessionId: nil,
            wasForeground: true
        ))
    }

    func testReportsPreviousUncleanForegroundExitAsAppCrashStat() {
        let defaults = UserDefaults.standard
        let keys = [
            "CapacitorUpdater.appSessionId",
            "CapacitorUpdater.appSessionForeground",
            "CapacitorUpdater.appSessionStartedAt",
            "CapacitorUpdater.lastReportedUncleanSessionId"
        ]
        keys.forEach { defaults.removeObject(forKey: $0) }
        defer { keys.forEach { defaults.removeObject(forKey: $0) } }

        defaults.set("session-unclean", forKey: "CapacitorUpdater.appSessionId")
        defaults.set(true, forKey: "CapacitorUpdater.appSessionForeground")
        defaults.set("1760000000000", forKey: "CapacitorUpdater.appSessionStartedAt")

        let implementation = HealthStatsCapgoUpdater()
        let tracker = AppHealthTracker(implementation: implementation)

        tracker.reportPreviousUncleanForegroundExit()

        XCTAssertEqual(implementation.sentStatsActions, ["app_crash"])
        XCTAssertEqual(implementation.lastStatsVersionName, "1.0.0")
        XCTAssertEqual(implementation.lastStatsOldVersionName, "")
        XCTAssertEqual(implementation.lastStatsMetadata?["exit_reason"], "unclean_foreground_exit")
        XCTAssertEqual(implementation.lastStatsMetadata?["exit_source"], "ios_session_marker")
        XCTAssertEqual(implementation.lastStatsMetadata?["previous_session_id"], "session-unclean")
        XCTAssertEqual(implementation.lastStatsMetadata?["session_started_at"], "1760000000000")

        implementation.sentStatsActions.removeAll()
        tracker.reportPreviousUncleanForegroundExit()

        XCTAssertTrue(implementation.sentStatsActions.isEmpty)
    }

    func testReportsMemoryWarningAsHealthStat() {
        let implementation = HealthStatsCapgoUpdater()
        let tracker = AppHealthTracker(implementation: implementation)

        tracker.reportMemoryWarning()

        XCTAssertEqual(implementation.sentStatsActions, ["app_memory_warning"])
        XCTAssertEqual(implementation.lastStatsVersionName, "1.0.0")
        XCTAssertEqual(implementation.lastStatsOldVersionName, "")
        XCTAssertEqual(implementation.lastStatsMetadata, ["source": "ios_memory_warning"])
    }

    func testMapsWebViewErrorTypesToStatsActions() {
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "javascript_error"), "webview_javascript_error")
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "unhandled_rejection"), "webview_unhandled_rejection")
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "resource_error"), "webview_resource_error")
        XCTAssertEqual(
            WebViewStatsReporter.statsAction(for: "security_policy_violation"),
            "webview_security_policy_violation"
        )
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "webview_unclean_restart"), "webview_unclean_restart")
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "render_process_gone"), "webview_render_process_gone")
        XCTAssertEqual(
            WebViewStatsReporter.statsAction(for: "web_content_process_terminated"),
            "webview_content_process_terminated"
        )
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "webview_dom_content_loaded"), "webview_dom_content_loaded")
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "webview_page_loaded"), "webview_page_loaded")
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "unknown"), "webview_javascript_error")
    }

    func testBuildWebViewErrorMetadataKeepsUsefulFields() {
        let metadata = WebViewStatsReporter.buildMetadata([
            "type": "javascript_error",
            "message": "boom",
            "source": "app.js",
            "line": "10",
            "column": "20",
            "stack": String(repeating: "x", count: 3_000),
            "href": "capacitor://localhost",
            "session_id": "session-1",
            "duration_ms": "123",
            "page_started_at": "456"
        ])

        XCTAssertEqual(metadata["error_type"], "javascript_error")
        XCTAssertEqual(metadata["message"], "boom")
        XCTAssertEqual(metadata["source"], "app.js")
        XCTAssertEqual(metadata["line"], "10")
        XCTAssertEqual(metadata["column"], "20")
        XCTAssertEqual(metadata["href"], "capacitor://localhost")
        XCTAssertEqual(metadata["session_id"], "session-1")
        XCTAssertEqual(metadata["duration_ms"], "123")
        XCTAssertEqual(metadata["page_started_at"], "456")
        XCTAssertEqual(metadata["stack"]?.count, 2_048)
        XCTAssertNil(metadata["tag_name"])
    }

    func testManifestEntriesParsesNSDictionaryBridgeItems() throws {
        let plugin = TestableCapacitorUpdaterPlugin()
        let nsManifest: [Any] = [
            NSDictionary(dictionary: [
                "file_name": "index.html",
                "file_hash": "abc123",
                "download_url": "https://example.com/index.html"
            ])
        ]
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "manifest-nsdictionary",
            options: ["manifest": nsManifest],
            success: { _, _ in },
            error: { _ in
                XCTFail("manifest bridge test should not error")
            }
        ))

        XCTAssertNil(call.getArray("manifest"))
        let manifestArray = try XCTUnwrap(plugin.manifestOptions(call))
        XCTAssertEqual(manifestArray.count, 1)
        let entries = try XCTUnwrap(plugin.manifestEntries(from: manifestArray))
        XCTAssertEqual(entries.count, 1)
        XCTAssertEqual(entries[0].file_name, "index.html")
        XCTAssertEqual(entries[0].file_hash, "abc123")
        XCTAssertEqual(entries[0].download_url, "https://example.com/index.html")
    }

    func testReportWebViewLoadStatsForwardsTimingMetadata() throws {
        let implementation = HealthStatsCapgoUpdater()
        let reporter = WebViewStatsReporter(implementation: implementation)
        var resolved = false
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "webview-load-stat",
            options: [
                "type": "webview_dom_content_loaded",
                "message": "WebView DOM content loaded",
                "duration_ms": "123",
                "page_started_at": "456",
                "session_id": "session-1"
            ],
            success: { _, _ in
                resolved = true
            },
            error: { _ in
                XCTFail("reportError should resolve successful WebView load stats")
            }
        ))

        reporter.reportError(call)

        XCTAssertTrue(resolved)
        XCTAssertEqual(implementation.sentStatsActions, ["webview_dom_content_loaded"])
        XCTAssertEqual(implementation.lastStatsVersionName, "1.0.0")
        XCTAssertEqual(implementation.lastStatsMetadata?["duration_ms"], "123")
        XCTAssertEqual(implementation.lastStatsMetadata?["page_started_at"], "456")
        XCTAssertEqual(implementation.lastStatsMetadata?["session_id"], "session-1")
    }

    func testBuildWebViewErrorMetadataSanitizesUrlValues() {
        let scheme = "https"
        let host = "example.com"
        let userInfo = ["user", "value"].joined(separator: ":") + "@"
        let sourceQuery = "cache=123"
        let hrefQuery = "debug=true"
        let metadata = WebViewStatsReporter.buildMetadata([
            "source": "\(scheme)://\(userInfo)\(host):8443/assets/app.js?\(sourceQuery)#L10",
            "href": "\(scheme)://\(host)/users/123456/dashboard?\(hrefQuery)#frag",
            "previous_href": "app.js?\(sourceQuery)#frag"
        ])

        XCTAssertEqual(metadata["source"], "\(scheme)://\(host):8443/assets/app.js")
        XCTAssertEqual(metadata["href"], "\(scheme)://\(host)/users/redacted/dashboard")
        XCTAssertEqual(metadata["previous_href"], "app.js")
        XCTAssertFalse(metadata["source"]?.contains(sourceQuery) ?? true)
        XCTAssertFalse(metadata["href"]?.contains(hrefQuery) ?? true)
    }

    func testWebViewStatsReporterScriptCapturesRuntimeAndRestartSignals() {
        let script = WebViewStatsReporter.script

        XCTAssertTrue(script.contains("unhandledrejection"))
        XCTAssertTrue(script.contains("resource_error"))
        XCTAssertTrue(script.contains("securitypolicyviolation"))
        XCTAssertTrue(script.contains("webview_unclean_restart"))
        XCTAssertTrue(script.contains("webview_dom_content_loaded"))
        XCTAssertTrue(script.contains("webview_page_loaded"))
        XCTAssertTrue(script.contains("reportWebViewError"))
    }

    private func makeDelayConditionsJSON() throws -> String {
        let conditions = [
            ["kind": "kill", "value": ""],
            ["kind": "background", "value": "5000"]
        ]
        let data = try JSONSerialization.data(withJSONObject: conditions)
        return try XCTUnwrap(String(data: data, encoding: .utf8))
    }

    // MARK: - BundleInfo Tests

    func testBundleInfoInitialization() {
        let bundleInfo = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "abc123"
        )

        XCTAssertEqual(bundleInfo.getId(), "test-id")
        XCTAssertEqual(bundleInfo.getVersionName(), "1.0.0")
        XCTAssertEqual(bundleInfo.getStatus(), "pending")
        XCTAssertEqual(bundleInfo.getChecksum(), "abc123")
    }

    func testBundleInfoBuiltin() {
        let bundleInfo = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: "abc123"
        )

        XCTAssertTrue(bundleInfo.isBuiltin())
        XCTAssertFalse(bundleInfo.isUnknown())
    }

    func testBundleInfoUnknown() {
        let bundleInfo = BundleInfo(
            id: BundleInfo.VERSION_UNKNOWN,
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: "abc123"
        )

        XCTAssertTrue(bundleInfo.isUnknown())
        XCTAssertFalse(bundleInfo.isBuiltin())
    }

    func testBundleInfoErrorStatus() {
        let bundleInfo = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .ERROR,
            downloaded: Date(),
            checksum: "abc123"
        )

        XCTAssertTrue(bundleInfo.isErrorStatus())
        XCTAssertFalse(bundleInfo.isDeleted())
    }

    func testBundleInfoDeletedStatus() {
        let bundleInfo = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .DELETED,
            downloaded: Date(),
            checksum: "abc123"
        )

        XCTAssertTrue(bundleInfo.isDeleted())
        XCTAssertFalse(bundleInfo.isErrorStatus())
        XCTAssertFalse(bundleInfo.isDownloading())
    }

    func testBundleInfoDownloadingStatus() {
        let bundleInfo = BundleInfo(
            id: "stale-id",
            version: "2.0.0",
            status: .DOWNLOADING,
            downloaded: Date(),
            checksum: ""
        )

        XCTAssertTrue(bundleInfo.isDownloading())
        XCTAssertTrue(bundleInfo.isDownloaded())
        XCTAssertFalse(bundleInfo.isDeleted())
        XCTAssertFalse(bundleInfo.isDeleting())
        XCTAssertFalse(bundleInfo.isErrorStatus())
    }

    func testShouldRetryDownloadForIncompleteExistingBundles() {
        let pendingOnDisk = BundleInfo(
            id: "pending-id",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "abc123"
        )
        let pendingStale = BundleInfo(
            id: "pending-stale",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "abc123"
        )
        let downloading = BundleInfo(
            id: "downloading-id",
            version: "2.0.0",
            status: .DOWNLOADING,
            downloaded: Date(),
            checksum: ""
        )
        let deleting = BundleInfo(
            id: "deleting-id",
            version: "2.0.0",
            status: .DELETING,
            downloaded: Date(),
            checksum: "abc123"
        )
        let deleted = BundleInfo(
            id: "deleted-id",
            version: "2.0.0",
            status: .DELETED,
            downloaded: Date(),
            checksum: "abc123"
        )
        let interruptedError = BundleInfo(
            id: "error-id",
            version: "2.0.0",
            status: .ERROR,
            downloaded: Date(),
            checksum: ""
        )

        XCTAssertFalse(CapgoUpdater.shouldRetryDownloadForExistingBundle(
            pendingOnDisk,
            bundleOnDisk: true,
            incompleteRetryCount: 0,
            integrityBlocked: false,
            interruptedDownloadFailure: false,
            isCurrentBundle: false,
            isQueuedNext: true
        ))
        XCTAssertFalse(CapgoUpdater.shouldRetryDownloadForExistingBundle(
            pendingStale,
            bundleOnDisk: true,
            incompleteRetryCount: 0,
            integrityBlocked: false,
            interruptedDownloadFailure: false,
            isCurrentBundle: false,
            isQueuedNext: false
        ))
        XCTAssertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(
            pendingStale,
            bundleOnDisk: false,
            incompleteRetryCount: 0,
            integrityBlocked: false,
            interruptedDownloadFailure: false,
            isCurrentBundle: false,
            isQueuedNext: false
        ))
        XCTAssertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(
            downloading,
            bundleOnDisk: false,
            incompleteRetryCount: 0,
            integrityBlocked: false,
            interruptedDownloadFailure: false,
            isCurrentBundle: false,
            isQueuedNext: false
        ))
        XCTAssertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(
            deleting,
            bundleOnDisk: true,
            incompleteRetryCount: 0,
            integrityBlocked: false,
            interruptedDownloadFailure: false,
            isCurrentBundle: false,
            isQueuedNext: false
        ))
        XCTAssertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(
            deleted,
            bundleOnDisk: false,
            incompleteRetryCount: 0,
            integrityBlocked: false,
            interruptedDownloadFailure: false,
            isCurrentBundle: false,
            isQueuedNext: false
        ))
        XCTAssertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(
            interruptedError,
            bundleOnDisk: false,
            incompleteRetryCount: 0,
            integrityBlocked: false,
            interruptedDownloadFailure: false,
            isCurrentBundle: false,
            isQueuedNext: false
        ))
        XCTAssertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(
            interruptedError,
            bundleOnDisk: false,
            incompleteRetryCount: 0,
            integrityBlocked: true,
            interruptedDownloadFailure: false,
            isCurrentBundle: false,
            isQueuedNext: false
        ))
        XCTAssertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(
            interruptedError,
            bundleOnDisk: false,
            incompleteRetryCount: 0,
            integrityBlocked: false,
            interruptedDownloadFailure: true,
            isCurrentBundle: false,
            isQueuedNext: false
        ))
        XCTAssertFalse(CapgoUpdater.shouldRetryDownloadForExistingBundle(
            interruptedError,
            bundleOnDisk: false,
            incompleteRetryCount: CapgoUpdater.maxIncompleteDownloadRetries,
            integrityBlocked: false,
            interruptedDownloadFailure: true,
            isCurrentBundle: false,
            isQueuedNext: false
        ))
        XCTAssertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(
            interruptedError,
            bundleOnDisk: false,
            incompleteRetryCount: 0,
            integrityBlocked: true,
            interruptedDownloadFailure: true,
            isCurrentBundle: false,
            isQueuedNext: false
        ))
    }

    func testInterruptedDownloadingBundleRetriesDespiteVersionInProgress() {
        let plugin = TestableCapacitorUpdaterPlugin()
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))
        plugin.implementation = updater
        plugin.setVersionDownloadInProgressForTesting(version: "2.0.0")

        let bundleId = "downloading-id"
        updater.markInterruptedDownloadBundle(bundleId: bundleId)
        defer {
            updater.clearInterruptedDownloadBundle(bundleId: bundleId)
        }

        let downloading = BundleInfo(
            id: bundleId,
            version: "2.0.0",
            status: .DOWNLOADING,
            downloaded: Date(),
            checksum: ""
        )
        let current = BundleInfo(
            id: "current-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )

        XCTAssertTrue(
            plugin.shouldRetryDownloadForExistingBundleForTesting(downloading, latestVersionName: "2.0.0", current: current)
        )

        let otherDownloading = BundleInfo(
            id: "other-id",
            version: "2.0.0",
            status: .DOWNLOADING,
            downloaded: Date(),
            checksum: ""
        )
        XCTAssertFalse(
            plugin.shouldRetryDownloadForExistingBundleForTesting(otherDownloading, latestVersionName: "2.0.0", current: current)
        )
    }

    func testIncompleteDownloadRetryReservationChargesNextStart() {
        let updater = CapgoUpdater()
        let version = "retry-accounting-\(UUID().uuidString)"
        defer {
            updater.resetIncompleteDownloadRetryCount(version: version)
        }

        // A first download with no admitted retry and no reservation is free.
        updater.chargeIncompleteDownloadRetry(version: version, admittedRetry: false)
        XCTAssertEqual(updater.incompleteDownloadRetryCount(version: version), 0)

        // A reservation written before the old record is deleted survives process death and charges the restart.
        updater.reserveIncompleteDownloadRetry(version: version)
        XCTAssertTrue(updater.hasIncompleteDownloadRetryReservation(version: version))
        updater.chargeIncompleteDownloadRetry(version: version, admittedRetry: false)
        XCTAssertEqual(updater.incompleteDownloadRetryCount(version: version), 1)
        XCTAssertFalse(updater.hasIncompleteDownloadRetryReservation(version: version))

        // Integrity-blocked versions keep their block and count until a successful install resets them.
        updater.markIntegrityBlockedVersion(version: version)
        updater.chargeIncompleteDownloadRetry(version: version, admittedRetry: true)
        XCTAssertEqual(updater.incompleteDownloadRetryCount(version: version), 2)
        XCTAssertTrue(updater.isIntegrityBlockedVersion(version: version))

        // The cap check and charge are atomic: the last slot is charged once, then admitted retries are refused.
        XCTAssertTrue(updater.chargeIncompleteDownloadRetry(version: version, admittedRetry: true))
        XCTAssertEqual(updater.incompleteDownloadRetryCount(version: version), CapgoUpdater.maxIncompleteDownloadRetries)
        XCTAssertFalse(updater.chargeIncompleteDownloadRetry(version: version, admittedRetry: true))
        XCTAssertEqual(updater.incompleteDownloadRetryCount(version: version), CapgoUpdater.maxIncompleteDownloadRetries)
        updater.resetIncompleteDownloadRetryCount(version: version)
        XCTAssertEqual(updater.incompleteDownloadRetryCount(version: version), 0)
        XCTAssertFalse(updater.isIntegrityBlockedVersion(version: version))
    }

    func testBuildUserAgentStripsNonIsoCharacters() {
        let ua = CapgoUpdater.buildUserAgent(appId: "com.example.Тест", pluginVersion: "1.2.3🔥", versionOs: "18 😊")
        XCTAssertEqual(ua, "CapacitorUpdater/1.2.3 (com.example.) ios/18")
    }

    func testBuildUserAgentFallsBackToUnknown() {
        let ua = CapgoUpdater.buildUserAgent(appId: "", pluginVersion: "", versionOs: "")
        XCTAssertEqual(ua, "CapacitorUpdater/unknown (unknown) ios/unknown")
    }

    func testBundleInfoEncodeDecode() throws {
        let originalBundle = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )

        // Encode
        let encoder = JSONEncoder()
        let data = try encoder.encode(originalBundle)

        // Decode
        let decoder = JSONDecoder()
        let decodedBundle = try decoder.decode(BundleInfo.self, from: data)

        XCTAssertEqual(decodedBundle.getId(), originalBundle.getId())
        XCTAssertEqual(decodedBundle.getVersionName(), originalBundle.getVersionName())
        XCTAssertEqual(decodedBundle.getStatus(), originalBundle.getStatus())
        XCTAssertEqual(decodedBundle.getChecksum(), originalBundle.getChecksum())
    }

    func testShouldResetForForeignBundleWhenPathIsSetButBundleIsNotStored() {
        XCTAssertTrue(CapgoUpdater.shouldResetForForeignBundle(
            bundlePath: "/data/user/0/app/files/versions/abc123",
            isBuiltin: false,
            hasStoredBundleInfo: false
        ))
    }

    func testShouldNotResetForForeignBundleWhenBundleIsBuiltin() {
        XCTAssertFalse(CapgoUpdater.shouldResetForForeignBundle(
            bundlePath: "public",
            isBuiltin: true,
            hasStoredBundleInfo: false
        ))
    }

    func testShouldNotResetForForeignBundleWhenBundleIsStored() {
        XCTAssertFalse(CapgoUpdater.shouldResetForForeignBundle(
            bundlePath: "/data/user/0/app/files/versions/abc123",
            isBuiltin: false,
            hasStoredBundleInfo: true
        ))
    }

    // MARK: - BundleStatus Tests

    func testBundleStatusLocalization() {
        XCTAssertEqual(BundleStatus.SUCCESS.localizedString, "success")
        XCTAssertEqual(BundleStatus.ERROR.localizedString, "error")
        XCTAssertEqual(BundleStatus.PENDING.localizedString, "pending")
        XCTAssertEqual(BundleStatus.DELETED.localizedString, "deleted")
        XCTAssertEqual(BundleStatus.DELETING.localizedString, "deleting")
        XCTAssertEqual(BundleStatus.DOWNLOADING.localizedString, "downloading")
    }

    func testBundleStatusStoredValue() {
        XCTAssertEqual(BundleStatus.SUCCESS.storedValue, "success")
        XCTAssertEqual(BundleStatus.ERROR.storedValue, "error")
        XCTAssertEqual(BundleStatus.PENDING.storedValue, "pending")
        XCTAssertEqual(BundleStatus.DELETED.storedValue, "deleted")
        XCTAssertEqual(BundleStatus.DELETING.storedValue, "deleting")
        XCTAssertEqual(BundleStatus.DOWNLOADING.storedValue, "downloading")
    }

    func testBundleStatusFromLocalizedString() {
        XCTAssertEqual(BundleStatus(localizedString: "success"), BundleStatus.SUCCESS)
        XCTAssertEqual(BundleStatus(localizedString: "error"), BundleStatus.ERROR)
        XCTAssertEqual(BundleStatus(localizedString: "pending"), BundleStatus.PENDING)
        XCTAssertEqual(BundleStatus(localizedString: "deleted"), BundleStatus.DELETED)
        XCTAssertEqual(BundleStatus(localizedString: "deleting"), BundleStatus.DELETING)
        XCTAssertEqual(BundleStatus(localizedString: "downloading"), BundleStatus.DOWNLOADING)
        XCTAssertNil(BundleStatus(localizedString: "invalid"))
    }

    func testBundleStatusEncodesStableStoredValue() throws {
        let data = try JSONEncoder().encode(BundleStatus.SUCCESS)
        XCTAssertEqual(String(data: data, encoding: .utf8), "\"success\"")
    }

    func testBundleStatusEncodesDeletingStoredValue() throws {
        let data = try JSONEncoder().encode(BundleStatus.DELETING)
        let decoded = try JSONDecoder().decode(BundleStatus.self, from: data)
        XCTAssertEqual(decoded, BundleStatus.DELETING)
        XCTAssertEqual(decoded.storedValue, "deleting")
    }

    func testRestoreBundleStatusIfPresentSkipsDeletingBundle() {
        let updater = BundleRestoreTestCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))
        let bundleId = "deleting-bundle"
        updater.existingBundleIds.insert(bundleId)
        let deleting = BundleInfo(
            id: bundleId,
            version: "1.0.0",
            status: .DELETING,
            downloaded: Date(),
            checksum: "abc"
        )
        XCTAssertTrue(updater.saveBundleInfo(id: bundleId, bundle: deleting))
        updater.restoreBundleStatusIfPresent(id: bundleId, status: BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(updater.getBundleInfo(id: bundleId).getStatus(), BundleStatus.DELETING.storedValue)
    }

    func testRestoreBundleStatusIfPresentPreservesErrorMark() {
        let updater = BundleRestoreTestCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))
        let bundleId = "preview-target"
        updater.existingBundleIds.insert(bundleId)
        let errorBundle = BundleInfo(
            id: bundleId,
            version: "2.0.0",
            status: .ERROR,
            downloaded: Date(),
            checksum: "abc"
        )
        XCTAssertTrue(updater.saveBundleInfo(id: bundleId, bundle: errorBundle))
        updater.restoreBundleStatusIfPresent(id: bundleId, status: BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(updater.getBundleInfo(id: bundleId).getStatus(), BundleStatus.ERROR.storedValue)
    }

    func testRestoreBundleStatusIfPresentRestoresLiveBundle() {
        let updater = BundleRestoreTestCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))
        let bundleId = "pending-bundle"
        updater.existingBundleIds.insert(bundleId)
        let pending = BundleInfo(
            id: bundleId,
            version: "1.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "abc"
        )
        XCTAssertTrue(updater.saveBundleInfo(id: bundleId, bundle: pending))
        updater.restoreBundleStatusIfPresent(id: bundleId, status: BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(updater.getBundleInfo(id: bundleId).getStatus(), BundleStatus.SUCCESS.storedValue)
    }

    func testBundleStatusDecodesLegacyCaseKeyObject() throws {
        let data = try XCTUnwrap("""
        {"SUCCESS":{}}
        """.data(using: .utf8))

        let decoded = try JSONDecoder().decode(BundleStatus.self, from: data)

        XCTAssertEqual(decoded, .SUCCESS)
    }

    func testBundleInfoDecodesLegacyBundleStatusObject() throws {
        let data = try XCTUnwrap("""
        {"downloaded":"1970-01-01T00:00:00.000Z","id":"test-id","version":"1.0.0","checksum":"abc123","status":{"SUCCESS":{}}}
        """.data(using: .utf8))

        let decodedBundle = try JSONDecoder().decode(BundleInfo.self, from: data)

        XCTAssertEqual(decodedBundle.getId(), "test-id")
        XCTAssertEqual(decodedBundle.getVersionName(), "1.0.0")
        XCTAssertEqual(decodedBundle.getChecksum(), "abc123")
        XCTAssertEqual(decodedBundle.getStatus(), BundleStatus.SUCCESS.storedValue)
    }

    func testSetChannelRejectsNonSuccessStatusWithoutPersistingDefaultChannel() throws {
        let updater = ChannelRequestCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))
        updater.channelUrl = channelSelfTestURLString
        updater.defaultChannel = "stable"

        let channelURL = try channelSelfTestURL()
        let response = try XCTUnwrap(HTTPURLResponse(url: channelURL, statusCode: 401, httpVersion: nil, headerFields: nil))
        let responseData = try XCTUnwrap("""
        {"status":"error","message":"Unauthorized"}
        """.data(using: .utf8))
        updater.requestResult = CapgoUpdater.RequestResult(data: responseData, response: response, error: nil, timedOut: false)

        let defaultsKey = "CapacitorUpdaterTests.defaultChannel.\(UUID().uuidString)"
        defer {
            UserDefaults.standard.removeObject(forKey: defaultsKey)
        }

        let fromSetKey = "\(defaultsKey).fromSet"
        let result = updater.setChannel(
            channel: "beta",
            defaultChannelKey: defaultsKey,
            defaultChannelFromSetChannelKey: fromSetKey,
            allowSetDefaultChannel: true
        )

        XCTAssertEqual(result.error, "response_error")
        XCTAssertEqual(result.message, "Unauthorized")
        XCTAssertEqual(updater.defaultChannel, "stable")
        XCTAssertNil(UserDefaults.standard.string(forKey: defaultsKey))
    }

    func testUnsetChannelClearsOverrideWhenAllowed() {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))
        updater.defaultChannel = "beta"

        let defaultsKey = "CapacitorUpdaterTests.defaultChannel.\(UUID().uuidString)"
        let fromSetKey = "\(defaultsKey).fromSet"
        UserDefaults.standard.set("beta", forKey: defaultsKey)
        defer {
            UserDefaults.standard.removeObject(forKey: defaultsKey)
            UserDefaults.standard.removeObject(forKey: fromSetKey)
        }

        let result = updater.unsetChannel(
            defaultChannelKey: defaultsKey,
            defaultChannelFromSetChannelKey: fromSetKey,
            configDefaultChannel: "stable",
            allowSetDefaultChannel: true
        )

        XCTAssertEqual(result.status, "ok")
        XCTAssertEqual(result.message, "Channel override removed")
        XCTAssertEqual(updater.defaultChannel, "stable")
        XCTAssertNil(UserDefaults.standard.string(forKey: defaultsKey))
    }

    func testUnsetChannelRejectsWhenDisabledByConfig() {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))
        updater.defaultChannel = "beta"

        let defaultsKey = "CapacitorUpdaterTests.defaultChannel.\(UUID().uuidString)"
        let fromSetKey = "\(defaultsKey).fromSet"
        UserDefaults.standard.set("beta", forKey: defaultsKey)
        defer {
            UserDefaults.standard.removeObject(forKey: defaultsKey)
            UserDefaults.standard.removeObject(forKey: fromSetKey)
        }

        let result = updater.unsetChannel(
            defaultChannelKey: defaultsKey,
            defaultChannelFromSetChannelKey: fromSetKey,
            configDefaultChannel: "stable",
            allowSetDefaultChannel: false
        )

        XCTAssertEqual(result.error, "disabled_by_config")
        XCTAssertEqual(result.message, "unsetChannel is disabled by configuration")
        XCTAssertEqual(updater.defaultChannel, "beta")
        XCTAssertEqual(UserDefaults.standard.string(forKey: defaultsKey), "beta")
    }

    func testDefaultChannelCleanupRunsWhenPersistenceDisabledDuringNativeBuildCleanup() {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.persistDefaultChannelOnReinstall = false

        XCTAssertTrue(
            testPlugin.shouldClearPersistedDefaultChannel(
                nativeBuildVersionChanged: true,
                resetWhenUpdate: true,
                restoredReinstall: false
            )
        )
    }

    func testDefaultChannelCleanupRunsForRestoredSameVersionReinstall() {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.persistDefaultChannelOnReinstall = false

        XCTAssertTrue(
            testPlugin.shouldClearPersistedDefaultChannel(
                nativeBuildVersionChanged: false,
                resetWhenUpdate: false,
                restoredReinstall: true
            )
        )
    }

    func testDefaultChannelCleanupKeepsChannelWhenPersistenceEnabled() {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.persistDefaultChannelOnReinstall = true

        XCTAssertFalse(
            testPlugin.shouldClearPersistedDefaultChannel(
                nativeBuildVersionChanged: true,
                resetWhenUpdate: true,
                restoredReinstall: true
            )
        )
    }

    func testDefaultChannelCleanupKeepsChannelWhenNativeBuildDoesNotChange() {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.persistDefaultChannelOnReinstall = false

        XCTAssertFalse(
            testPlugin.shouldClearPersistedDefaultChannel(
                nativeBuildVersionChanged: false,
                resetWhenUpdate: true,
                restoredReinstall: false
            )
        )
    }

    func testDefaultChannelCleanupKeepsChannelWhenNativeCleanupIsDisabled() {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.persistDefaultChannelOnReinstall = false

        XCTAssertFalse(
            testPlugin.shouldClearPersistedDefaultChannel(
                nativeBuildVersionChanged: true,
                resetWhenUpdate: false,
                restoredReinstall: false
            )
        )
    }

    #if CAPGO_UPDATER_PREVIEW
    func testDefaultChannelCleanupClearsRestoredPreviewSnapshot() throws {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        let defaultChannelKey = "CapacitorUpdater.defaultChannel"
        let previewChannelKey = "CapacitorUpdater.previewPreviousDefaultChannel"
        let previewChannelWasSetKey = "CapacitorUpdater.previewPreviousDefaultChannelWasSet"
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorUpdaterTests.\(UUID().uuidString)", isDirectory: true)
        let stateFile = directory.appendingPathComponent("state")
        let previewSnapshotFile = directory.appendingPathComponent("preview")
        defer {
            try? FileManager.default.removeItem(at: directory)
            UserDefaults.standard.removeObject(forKey: defaultChannelKey)
            UserDefaults.standard.removeObject(forKey: previewChannelKey)
            UserDefaults.standard.removeObject(forKey: previewChannelWasSetKey)
        }
        UserDefaults.standard.set("stale", forKey: defaultChannelKey)
        UserDefaults.standard.set("stale", forKey: previewChannelKey)
        UserDefaults.standard.set(true, forKey: previewChannelWasSetKey)

        XCTAssertTrue(testPlugin.clearPersistedDefaultChannel(
            stateFile: stateFile,
            previewSnapshotFile: previewSnapshotFile
        ))
        let state = testPlugin.defaultChannelState(file: stateFile)
        XCTAssertTrue(state.exists)
        XCTAssertNil(state.channel)
        XCTAssertEqual(testPlugin.defaultChannelPreviewSnapshot(file: previewSnapshotFile), .invalidated)

        XCTAssertNil(UserDefaults.standard.object(forKey: defaultChannelKey))
        XCTAssertNil(UserDefaults.standard.object(forKey: previewChannelKey))
        XCTAssertNil(UserDefaults.standard.object(forKey: previewChannelWasSetKey))
    }

    func testDefaultChannelCleanupReportsStateWriteFailure() throws {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        let defaultChannelKey = "CapacitorUpdater.defaultChannel"
        let nonDirectory = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorUpdaterTests.\(UUID().uuidString)")
        let stateFile = nonDirectory.appendingPathComponent("state")
        let previewSnapshotFile = nonDirectory.appendingPathComponent("preview")
        try Data().write(to: nonDirectory)
        defer {
            try? FileManager.default.removeItem(at: nonDirectory)
            UserDefaults.standard.removeObject(forKey: defaultChannelKey)
        }
        UserDefaults.standard.set("stale", forKey: defaultChannelKey)

        XCTAssertFalse(testPlugin.clearPersistedDefaultChannel(
            stateFile: stateFile,
            previewSnapshotFile: previewSnapshotFile
        ))
        XCTAssertFalse(FileManager.default.fileExists(atPath: stateFile.path))
        XCTAssertEqual(UserDefaults.standard.string(forKey: defaultChannelKey), "stale")
    }
    #endif

    func testDefaultChannelStatePersistsNewChannel() throws {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorUpdaterTests.\(UUID().uuidString)", isDirectory: true)
        let stateFile = directory.appendingPathComponent("state")
        defer {
            try? FileManager.default.removeItem(at: directory)
        }

        try testPlugin.persistDefaultChannelState(channel: "beta", file: stateFile)
        let state = testPlugin.defaultChannelState(file: stateFile)
        XCTAssertTrue(state.exists)
        XCTAssertEqual(state.channel, "beta")
    }

    #if CAPGO_UPDATER_PREVIEW
    func testDefaultChannelPreviewSnapshotStatesRoundTrip() throws {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorUpdaterTests.\(UUID().uuidString)", isDirectory: true)
        let snapshotFile = directory.appendingPathComponent("preview")
        defer {
            try? FileManager.default.removeItem(at: directory)
        }

        XCTAssertEqual(testPlugin.defaultChannelPreviewSnapshot(file: snapshotFile), .missing)

        try testPlugin.persistDefaultChannelPreviewSnapshot(channel: nil, file: snapshotFile)
        XCTAssertEqual(testPlugin.defaultChannelPreviewSnapshot(file: snapshotFile), .snapshot(nil))

        try testPlugin.persistDefaultChannelPreviewSnapshot(channel: "beta", file: snapshotFile)
        XCTAssertEqual(testPlugin.defaultChannelPreviewSnapshot(file: snapshotFile), .snapshot("beta"))

        try testPlugin.invalidateDefaultChannelPreviewSnapshot(file: snapshotFile)
        XCTAssertEqual(testPlugin.defaultChannelPreviewSnapshot(file: snapshotFile), .invalidated)
    }
    #endif

    func testUnreadableDefaultChannelStateFallsBackToUserDefaults() throws {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        let defaultChannelKey = "CapacitorUpdater.defaultChannel"
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorUpdaterTests.\(UUID().uuidString)", isDirectory: true)
        let stateFile = directory.appendingPathComponent("state")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data([0xFF]).write(to: stateFile)
        defer {
            try? FileManager.default.removeItem(at: directory)
            UserDefaults.standard.removeObject(forKey: defaultChannelKey)
        }
        UserDefaults.standard.set("beta", forKey: defaultChannelKey)

        let state = testPlugin.defaultChannelState(file: stateFile)
        XCTAssertFalse(state.isReadable)
        XCTAssertEqual(testPlugin.persistedDefaultChannel(stateFile: stateFile), "beta")
    }

    func testUnreadableDefaultChannelStateDoesNotRestoreWhenPersistenceDisabled() throws {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.persistDefaultChannelOnReinstall = false
        let defaultChannelKey = "CapacitorUpdater.defaultChannel"
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorUpdaterTests.\(UUID().uuidString)", isDirectory: true)
        let stateFile = directory.appendingPathComponent("state")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data([0xFF]).write(to: stateFile)
        defer {
            try? FileManager.default.removeItem(at: directory)
            UserDefaults.standard.removeObject(forKey: defaultChannelKey)
        }
        UserDefaults.standard.set("stale", forKey: defaultChannelKey)

        XCTAssertNil(testPlugin.persistedDefaultChannel(stateFile: stateFile))
    }

    func testDefaultChannelStateOverridesStaleUserDefaults() throws {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        let defaultChannelKey = "CapacitorUpdater.defaultChannel"
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorUpdaterTests.\(UUID().uuidString)", isDirectory: true)
        let stateFile = directory.appendingPathComponent("state")
        defer {
            try? FileManager.default.removeItem(at: directory)
            UserDefaults.standard.removeObject(forKey: defaultChannelKey)
        }
        UserDefaults.standard.set("stale", forKey: defaultChannelKey)

        try testPlugin.persistDefaultChannelState(channel: nil, file: stateFile)

        XCTAssertNil(testPlugin.persistedDefaultChannel(stateFile: stateFile))
    }

    func testDefaultChannelStateMirrorsDefaultsWithReinstallPersistenceEnabled() throws {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.persistDefaultChannelOnReinstall = true
        let defaultChannelKey = "CapacitorUpdater.defaultChannel"
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorUpdaterTests.\(UUID().uuidString)", isDirectory: true)
        let stateFile = directory.appendingPathComponent("state")
        defer {
            try? FileManager.default.removeItem(at: directory)
            UserDefaults.standard.removeObject(forKey: defaultChannelKey)
        }
        try testPlugin.persistDefaultChannelState(channel: nil, file: stateFile)
        UserDefaults.standard.set("beta", forKey: defaultChannelKey)

        XCTAssertTrue(testPlugin.persistDefaultChannelStateFromDefaults(stateFile: stateFile))
        XCTAssertEqual(testPlugin.defaultChannelState(file: stateFile).channel, "beta")
    }

    func testDefaultChannelStateWriteFailureInvalidatesAuthoritativeState() throws {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        let defaultChannelKey = "CapacitorUpdater.defaultChannel"
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorUpdaterTests.\(UUID().uuidString)", isDirectory: true)
        let stateFile = directory.appendingPathComponent("state", isDirectory: true)
        try FileManager.default.createDirectory(at: stateFile, withIntermediateDirectories: true)
        defer {
            try? FileManager.default.removeItem(at: directory)
            UserDefaults.standard.removeObject(forKey: defaultChannelKey)
        }
        UserDefaults.standard.set("beta", forKey: defaultChannelKey)

        XCTAssertTrue(testPlugin.persistDefaultChannelStateFromDefaults(stateFile: stateFile))
        XCTAssertFalse(FileManager.default.fileExists(atPath: stateFile.path))
        XCTAssertEqual(UserDefaults.standard.string(forKey: defaultChannelKey), "beta")
    }

    func testDefaultChannelCleanupFailurePreservesInstallMarkerRetry() throws {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        let marker = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorUpdaterTests.\(UUID().uuidString)")
        try Data().write(to: marker)
        defer {
            try? FileManager.default.removeItem(at: marker)
        }

        XCTAssertTrue(FileManager.default.fileExists(atPath: marker.path))
        try testPlugin.invalidateDefaultChannelInstallMarker(marker: marker)
        XCTAssertTrue(testPlugin.isRestoredReinstall(marker: marker, markerWasCreated: true))
    }

    func testDefaultChannelInstallMarkerFailureIsHandledOnce() throws {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        let markerDefaultsKey = "CapacitorUpdater.defaultChannelInstallMarkerCreated"
        let nonDirectory = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorUpdaterTests.\(UUID().uuidString)")
        let marker = nonDirectory.appendingPathComponent("marker")
        try Data().write(to: nonDirectory)
        defer {
            try? FileManager.default.removeItem(at: nonDirectory)
            UserDefaults.standard.removeObject(forKey: markerDefaultsKey)
        }
        UserDefaults.standard.set(true, forKey: markerDefaultsKey)

        XCTAssertTrue(testPlugin.isRestoredReinstall(marker: marker, markerWasCreated: true))
        testPlugin.prepareDefaultChannelInstallMarker(marker: marker, markerWasCreated: true)

        XCTAssertFalse(UserDefaults.standard.bool(forKey: markerDefaultsKey))
        XCTAssertFalse(testPlugin.isRestoredReinstall(marker: marker, markerWasCreated: false))
    }

    func testDefaultChannelInstallMarkerReappliesBackupExclusion() throws {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        let markerDefaultsKey = "CapacitorUpdater.defaultChannelInstallMarkerCreated"
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("CapacitorUpdaterTests.\(UUID().uuidString)", isDirectory: true)
        let marker = directory.appendingPathComponent("marker")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data().write(to: marker)
        var markerResourceValues = URLResourceValues()
        markerResourceValues.isExcludedFromBackup = false
        var mutableMarker = marker
        try mutableMarker.setResourceValues(markerResourceValues)
        defer {
            try? FileManager.default.removeItem(at: directory)
            UserDefaults.standard.removeObject(forKey: markerDefaultsKey)
        }
        UserDefaults.standard.set(true, forKey: markerDefaultsKey)

        testPlugin.prepareDefaultChannelInstallMarker(marker: marker, markerWasCreated: true)

        let resourceValues = try marker.resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(resourceValues.isExcludedFromBackup, true)
    }

    func testGetChannelPersistsServerChannelAsDefaultChannel() throws {
        let updater = ChannelRequestCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))
        updater.channelUrl = channelSelfTestURLString

        let channelURL = try channelSelfTestURL()
        let response = try XCTUnwrap(HTTPURLResponse(url: channelURL, statusCode: 200, httpVersion: nil, headerFields: nil))
        let responseData = try XCTUnwrap("""
        {"channel":"company-a","status":"ok","allowSet":true}
        """.data(using: .utf8))
        updater.requestResult = CapgoUpdater.RequestResult(data: responseData, response: response, error: nil, timedOut: false)

        let defaultsKey = "CapacitorUpdaterTests.defaultChannel.\(UUID().uuidString)"
        defer {
            UserDefaults.standard.removeObject(forKey: defaultsKey)
        }

        let result = updater.getChannel(defaultChannelKey: defaultsKey)

        XCTAssertEqual(result.channel, "company-a")
        XCTAssertEqual(updater.defaultChannel, "company-a")
        XCTAssertEqual(UserDefaults.standard.string(forKey: defaultsKey), "company-a")
    }

    func testGetChannelDoesNotPersistBuiltinVersionNameAsDefaultChannel() {
        let updater = ChannelRequestCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))
        updater.defaultChannel = "stable"

        let defaultsKey = "CapacitorUpdaterTests.defaultChannel.\(UUID().uuidString)"
        defer {
            UserDefaults.standard.removeObject(forKey: defaultsKey)
        }

        updater.persistDefaultChannelFromResponse(channel: "builtin", status: "ok", defaultChannelKey: defaultsKey)

        XCTAssertEqual(updater.defaultChannel, "stable")
        XCTAssertNil(UserDefaults.standard.string(forKey: defaultsKey))
    }

    func testGetChannelDoesNotPersistDefaultStatusChannel() throws {
        let updater = ChannelRequestCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))
        updater.channelUrl = channelSelfTestURLString
        updater.defaultChannel = ""

        let channelURL = try channelSelfTestURL()
        let response = try XCTUnwrap(HTTPURLResponse(url: channelURL, statusCode: 200, httpVersion: nil, headerFields: nil))
        let responseData = try XCTUnwrap("""
        {"channel":"production","status":"default","allowSet":true}
        """.data(using: .utf8))
        updater.requestResult = CapgoUpdater.RequestResult(data: responseData, response: response, error: nil, timedOut: false)

        let defaultsKey = "CapacitorUpdaterTests.defaultChannel.\(UUID().uuidString)"
        defer {
            UserDefaults.standard.removeObject(forKey: defaultsKey)
        }

        let result = updater.getChannel(defaultChannelKey: defaultsKey)

        XCTAssertEqual(result.channel, "production")
        XCTAssertEqual(result.status, "default")
        XCTAssertEqual(updater.defaultChannel, "")
        XCTAssertNil(UserDefaults.standard.string(forKey: defaultsKey))
    }

    func testPersistDefaultChannelFromResponseIgnoresDefaultStatus() {
        let updater = persistDefaultChannelTestUpdater(defaultChannel: "dev")

        let defaultsKey = "CapacitorUpdaterTests.defaultChannel.\(UUID().uuidString)"
        UserDefaults.standard.set("dev", forKey: defaultsKey)
        defer {
            UserDefaults.standard.removeObject(forKey: defaultsKey)
        }

        updater.persistDefaultChannelFromResponse(channel: "production", status: "default", defaultChannelKey: defaultsKey)

        XCTAssertEqual(updater.defaultChannel, "dev")
        XCTAssertEqual(UserDefaults.standard.string(forKey: defaultsKey), "dev")
    }

    func testPersistDefaultChannelFromResponseClearsStaleDefaultFallback() {
        let updater = persistDefaultChannelTestUpdater(defaultChannel: "production")

        let defaultsKey = "CapacitorUpdaterTests.defaultChannel.\(UUID().uuidString)"
        UserDefaults.standard.set("production", forKey: defaultsKey)
        defer {
            UserDefaults.standard.removeObject(forKey: defaultsKey)
        }

        updater.persistDefaultChannelFromResponse(
            channel: "production",
            status: "default",
            defaultChannelKey: defaultsKey,
            configDefaultChannel: "stable"
        )

        XCTAssertEqual(updater.defaultChannel, "stable")
        XCTAssertNil(UserDefaults.standard.string(forKey: defaultsKey))
    }

    func testPersistDefaultChannelFromResponsePreservesSetChannelOnDefaultStatus() {
        let updater = persistDefaultChannelTestUpdater(defaultChannel: "company-a")

        let defaultsKey = "CapacitorUpdaterTests.defaultChannel.\(UUID().uuidString)"
        let fromSetKey = "\(defaultsKey).fromSet"
        UserDefaults.standard.set("company-a", forKey: defaultsKey)
        UserDefaults.standard.set(true, forKey: fromSetKey)
        defer {
            UserDefaults.standard.removeObject(forKey: defaultsKey)
            UserDefaults.standard.removeObject(forKey: fromSetKey)
        }

        updater.persistDefaultChannelFromResponse(
            channel: "company-a",
            status: "default",
            defaultChannelKey: defaultsKey,
            defaultChannelFromSetChannelKey: fromSetKey,
            configDefaultChannel: "stable"
        )

        XCTAssertEqual(updater.defaultChannel, "company-a")
        XCTAssertEqual(UserDefaults.standard.string(forKey: defaultsKey), "company-a")
        XCTAssertTrue(UserDefaults.standard.bool(forKey: fromSetKey))
    }

    func testPersistDefaultChannelFromResponseKeepsSetChannelMarkerAfterOverrideRefresh() {
        let updater = persistDefaultChannelTestUpdater(defaultChannel: "company-a")

        let defaultsKey = "CapacitorUpdaterTests.defaultChannel.\(UUID().uuidString)"
        let fromSetKey = "\(defaultsKey).fromSet"
        UserDefaults.standard.set("company-a", forKey: defaultsKey)
        UserDefaults.standard.set(true, forKey: fromSetKey)
        defer {
            UserDefaults.standard.removeObject(forKey: defaultsKey)
            UserDefaults.standard.removeObject(forKey: fromSetKey)
        }

        updater.persistDefaultChannelFromResponse(
            channel: "company-a",
            status: "ok",
            defaultChannelKey: defaultsKey,
            defaultChannelFromSetChannelKey: fromSetKey,
            configDefaultChannel: "stable"
        )
        updater.persistDefaultChannelFromResponse(
            channel: "company-a",
            status: "default",
            defaultChannelKey: defaultsKey,
            defaultChannelFromSetChannelKey: fromSetKey,
            configDefaultChannel: "stable"
        )

        XCTAssertEqual(updater.defaultChannel, "company-a")
        XCTAssertEqual(UserDefaults.standard.string(forKey: defaultsKey), "company-a")
        XCTAssertTrue(UserDefaults.standard.bool(forKey: fromSetKey))
    }

    // MARK: - DelayCondition Tests

    func testDelayConditionInitialization() {
        let condition = DelayCondition(kind: .background, value: "test-value")

        XCTAssertEqual(condition.getKind(), "background")
        XCTAssertEqual(condition.getValue(), "test-value")
    }

    func testDelayConditionWithStringInit() {
        let condition = DelayCondition(kind: "kill", value: "test-value")

        XCTAssertEqual(condition.getKind(), "kill")
        XCTAssertEqual(condition.getValue(), "test-value")
    }

    func testDelayConditionToJSON() {
        let condition = DelayCondition(kind: .nativeVersion, value: "1.0.0")
        let json = condition.toJSON()

        XCTAssertEqual(json["kind"], "nativeVersion")
        XCTAssertEqual(json["value"], "1.0.0")
    }

    func testDelayConditionEquality() {
        let condition1 = DelayCondition(kind: .date, value: "2023-01-01")
        let condition2 = DelayCondition(kind: .date, value: "2023-01-01")
        let condition3 = DelayCondition(kind: .date, value: "2023-01-02")

        XCTAssertTrue(condition1 == condition2)
        XCTAssertFalse(condition1 == condition3)
    }

    func testShouldConsumeOnLaunchDirectUpdateForOnLaunchAttempt() {
        XCTAssertTrue(CapacitorUpdaterPlugin.shouldConsumeOnLaunchDirectUpdate(directUpdateMode: "onLaunch", plannedDirectUpdate: true))
    }

    func testShouldNotConsumeOnLaunchDirectUpdateForNonLaunchAttempt() {
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldConsumeOnLaunchDirectUpdate(directUpdateMode: "onLaunch", plannedDirectUpdate: false))
    }

    func testShouldNotConsumeOnLaunchDirectUpdateForOtherModes() {
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldConsumeOnLaunchDirectUpdate(directUpdateMode: "always", plannedDirectUpdate: true))
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldConsumeOnLaunchDirectUpdate(directUpdateMode: "atInstall", plannedDirectUpdate: true))
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldConsumeOnLaunchDirectUpdate(directUpdateMode: "false", plannedDirectUpdate: true))
    }

    func testPeriodCheckDelayZeroDisablesPeriodicChecks() {
        XCTAssertEqual(CapacitorUpdaterPlugin.normalizedPeriodCheckDelaySeconds(0), 0)
    }

    func testPeriodCheckDelayNegativeDisablesPeriodicChecks() {
        XCTAssertEqual(CapacitorUpdaterPlugin.normalizedPeriodCheckDelaySeconds(-1), 0)
    }

    func testPeriodCheckDelayBelowMinimumClampsToTenMinutes() {
        XCTAssertEqual(CapacitorUpdaterPlugin.normalizedPeriodCheckDelaySeconds(1), 600)
        XCTAssertEqual(CapacitorUpdaterPlugin.normalizedPeriodCheckDelaySeconds(599), 600)
    }

    func testPeriodCheckDelayAtMinimumIsAllowed() {
        XCTAssertEqual(CapacitorUpdaterPlugin.normalizedPeriodCheckDelaySeconds(600), 600)
    }

    func testPeriodCheckDelayAboveMinimumIsPreserved() {
        XCTAssertEqual(CapacitorUpdaterPlugin.normalizedPeriodCheckDelaySeconds(3600), 3600)
    }

    #if CAPGO_UPDATER_PREVIEW
    func testCheckRevertSkipsRollbackDuringPreviewSession() {
        let previewPlugin = TestableCapacitorUpdaterPlugin()
        let previewImplementation = ResetTrackingCapgoUpdater()
        previewImplementation.currentBundleValue = BundleInfo(
            id: "preview-id",
            version: "preview",
            status: .PENDING,
            downloaded: Date(),
            checksum: "preview"
        )

        previewPlugin.implementation = previewImplementation
        previewPlugin.previewSessionEnabled = true

        previewPlugin.checkRevert()

        XCTAssertFalse(previewImplementation.resetCalled)
        XCTAssertFalse(previewPlugin.notifiedEventNames.contains("updateFailed"))
    }

    func testCheckRevertSkipsRollbackDuringPreviewTransition() {
        let previewPlugin = TestableCapacitorUpdaterPlugin()
        let previewImplementation = ResetTrackingCapgoUpdater()
        previewImplementation.currentBundleValue = BundleInfo(
            id: "preview-id",
            version: "preview",
            status: .PENDING,
            downloaded: Date(),
            checksum: "preview"
        )
        previewImplementation.previewSession = true

        previewPlugin.implementation = previewImplementation

        previewPlugin.checkRevert()

        XCTAssertFalse(previewImplementation.resetCalled)
        XCTAssertFalse(previewPlugin.notifiedEventNames.contains("updateFailed"))
    }

    func testTriggerUpdateCheckSkipsDuringPreviewSession() {
        let previewPlugin = TestableCapacitorUpdaterPlugin()
        let previewImplementation = ResetTrackingCapgoUpdater()
        previewImplementation.currentBundleValue = BundleInfo(
            id: "preview-id",
            version: "preview",
            status: .PENDING,
            downloaded: Date(),
            checksum: "preview"
        )

        previewPlugin.implementation = previewImplementation
        previewPlugin.previewSessionEnabled = true
        previewPlugin.setUpdateUrlForTesting("https://example.com/update")

        let status = previewPlugin.triggerBackgroundUpdateCheck()

        XCTAssertEqual(status, "unavailable")
        XCTAssertFalse(previewImplementation.resetCalled)
        XCTAssertFalse(previewPlugin.notifiedEventNames.contains("updateAvailable"))
        XCTAssertFalse(previewPlugin.notifiedEventNames.contains("downloadFailed"))
        XCTAssertFalse(previewPlugin.notifiedEventNames.contains("updateCheckResult"))
    }
    #endif

    func testPendingResetDiscardsOnlyMatchingBelowNativeQueue() {
        let plugin = ResetTestableCapacitorUpdaterPlugin()
        let updater = ResetTrackingCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        plugin.implementation = updater
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        let low = BundleInfo(id: "old", version: "1.9.9", status: .PENDING, downloaded: Date(), checksum: "a")
        updater.nextBundleValue = low
        let defaults = UserDefaults.standard
        let saved = defaults.object(forKey: "nextVersion")
        defer { defaults.set(saved, forKey: "nextVersion") }

        defaults.set(low.getId(), forKey: "nextVersion")
        XCTAssertFalse(plugin._reset(toLastSuccessful: false, usePendingBundle: true))
        XCTAssertNil(defaults.string(forKey: "nextVersion"))

        // A newer selection reached storage after the reset read the rejected bundle.
        defaults.set("newer", forKey: "nextVersion")
        XCTAssertFalse(plugin._reset(toLastSuccessful: false, usePendingBundle: true))
        XCTAssertEqual(defaults.string(forKey: "nextVersion"), "newer")
        XCTAssertEqual(updater.prepareResetStateForTransitionCalls, 0)
        XCTAssertEqual(updater.stagePendingReloadCalls, 0)
        XCTAssertEqual(updater.restoreResetStateCalls, 0)
    }

    func testResetToPendingWithoutInstallablePendingBundleDoesNotResetState() {
        let resetPlugin = ResetTestableCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetImplementation.nextBundleValue = BundleInfo(
            id: "pending-id",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "pending"
        )
        resetImplementation.canSetResult = false

        resetPlugin.implementation = resetImplementation

        XCTAssertFalse(resetPlugin._reset(toLastSuccessful: false, usePendingBundle: true))
        XCTAssertEqual(resetImplementation.canSetCalls, 1)
        XCTAssertEqual(resetImplementation.setCalls, 0)
        XCTAssertEqual(resetImplementation.stagePendingReloadCalls, 0)
        XCTAssertFalse(resetImplementation.resetCalled)
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 0)
    }

    func testResetToPendingFinalizesAfterSuccessfulStaging() {
        let resetPlugin = ResetTestableCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetImplementation.nextBundleValue = BundleInfo(
            id: "pending-id",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "pending"
        )

        resetPlugin.implementation = resetImplementation

        XCTAssertTrue(resetPlugin._reset(toLastSuccessful: false, usePendingBundle: true))
        XCTAssertEqual(resetImplementation.stagePendingReloadCalls, 1)
        XCTAssertEqual(resetImplementation.setCalls, 0)
        XCTAssertEqual(resetImplementation.finalizePendingReloadCalls, 1)
        XCTAssertEqual(resetImplementation.finalizedPendingReloadBundle?.getId(), "pending-id")
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 0)
    }

    func testResetToPendingRejectsWhenSupersededAfterFailedReload() {
        let resetPlugin = SupersedingReloadFailureCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetImplementation.nextBundleValue = BundleInfo(
            id: "pending-id",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "pending"
        )
        resetPlugin.implementation = resetImplementation

        XCTAssertFalse(resetPlugin._reset(toLastSuccessful: false, usePendingBundle: true))
        XCTAssertEqual(resetImplementation.stagePendingReloadCalls, 1)
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 0)
    }

    func testResetToPendingSkipsFinalizeWhenSupersededDuringReload() {
        let resetPlugin = SupersedingResetCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetImplementation.nextBundleValue = BundleInfo(
            id: "pending-id",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "pending"
        )

        resetPlugin.implementation = resetImplementation

        XCTAssertTrue(resetPlugin._reset(toLastSuccessful: false, usePendingBundle: true))
        XCTAssertEqual(resetImplementation.stagePendingReloadCalls, 1)
        XCTAssertEqual(resetImplementation.finalizePendingReloadCalls, 0)
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 0)
    }

    func testResetToPendingRestoresStateWhenSwitchFails() {
        let resetPlugin = ResetTestableCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetImplementation.nextBundleValue = BundleInfo(
            id: "pending-id",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "pending"
        )
        resetImplementation.stagePendingReloadResult = false

        resetPlugin.implementation = resetImplementation

        XCTAssertFalse(resetPlugin._reset(toLastSuccessful: false, usePendingBundle: true))
        XCTAssertFalse(resetImplementation.resetCalled)
        XCTAssertTrue(resetImplementation.prepareResetStateForTransitionCalled)
        XCTAssertFalse(resetImplementation.finalizeResetTransitionCalled)
        XCTAssertEqual(resetImplementation.canSetCalls, 1)
        XCTAssertEqual(resetImplementation.setCalls, 0)
        XCTAssertEqual(resetImplementation.stagePendingReloadCalls, 1)
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 1)
        XCTAssertEqual(resetImplementation.restoredState?.currentBundlePath, resetImplementation.capturedState.currentBundlePath)
        XCTAssertEqual(resetImplementation.restoredState?.fallbackBundleId, resetImplementation.capturedState.fallbackBundleId)
        XCTAssertEqual(resetImplementation.restoredState?.nextBundleId, resetImplementation.capturedState.nextBundleId)
    }

    func testResetToPendingRestoresLiveStateWhenReloadFails() {
        let resetPlugin = ReloadFailureCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetImplementation.nextBundleValue = BundleInfo(
            id: "pending-id",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "pending"
        )

        resetPlugin.implementation = resetImplementation

        XCTAssertFalse(resetPlugin._reset(toLastSuccessful: false, usePendingBundle: true))
        XCTAssertFalse(resetImplementation.resetCalled)
        XCTAssertTrue(resetImplementation.prepareResetStateForTransitionCalled)
        XCTAssertFalse(resetImplementation.finalizeResetTransitionCalled)
        XCTAssertEqual(resetImplementation.canSetCalls, 1)
        XCTAssertEqual(resetImplementation.setCalls, 0)
        XCTAssertEqual(resetImplementation.stagePendingReloadCalls, 1)
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 1)
        XCTAssertEqual(resetPlugin.restoreLiveBundleStateAfterFailedReloadCalls, 1)
        XCTAssertEqual(resetImplementation.restoredState?.currentBundlePath, resetImplementation.capturedState.currentBundlePath)
        XCTAssertEqual(resetImplementation.restoredState?.fallbackBundleId, resetImplementation.capturedState.fallbackBundleId)
        XCTAssertEqual(resetImplementation.restoredState?.nextBundleId, resetImplementation.capturedState.nextBundleId)
    }

    func testResetToPendingRestoresStateWhenBuiltinPendingReloadFails() {
        let resetPlugin = ReloadFailureCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetImplementation.nextBundleValue = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "builtin",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: "builtin"
        )

        resetPlugin.implementation = resetImplementation

        XCTAssertFalse(resetPlugin._reset(toLastSuccessful: false, usePendingBundle: true))
        XCTAssertFalse(resetImplementation.resetCalled)
        XCTAssertTrue(resetImplementation.prepareResetStateForTransitionCalled)
        XCTAssertFalse(resetImplementation.finalizeResetTransitionCalled)
        XCTAssertEqual(resetImplementation.canSetCalls, 1)
        XCTAssertEqual(resetImplementation.setCalls, 0)
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 1)
        XCTAssertEqual(resetPlugin.restoreLiveBundleStateAfterFailedReloadCalls, 1)
        XCTAssertEqual(resetImplementation.restoredState?.currentBundlePath, resetImplementation.capturedState.currentBundlePath)
        XCTAssertEqual(resetImplementation.restoredState?.fallbackBundleId, resetImplementation.capturedState.fallbackBundleId)
        XCTAssertEqual(resetImplementation.restoredState?.nextBundleId, resetImplementation.capturedState.nextBundleId)
    }

    #if CAPGO_UPDATER_PREVIEW
    func testLeavePreviewUsesBuiltinWhenPreviewFallbackIsMissing() {
        let resetPlugin = ResetTestableCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetImplementation.currentBundleValue = BundleInfo(
            id: "preview-id",
            version: "preview",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "preview"
        )
        resetImplementation.previewFallbackBundleValue = nil

        resetPlugin.implementation = resetImplementation

        XCTAssertTrue(resetPlugin.resetToPreviewFallbackBundle())
        XCTAssertEqual(resetImplementation.stagePreviewFallbackReloadCalls, 1)
        XCTAssertEqual(resetImplementation.stagedPreviewFallbackBundle?.getId(), BundleInfo.ID_BUILTIN)
        XCTAssertTrue(resetImplementation.finalizeResetTransitionCalled)
        XCTAssertEqual(resetImplementation.finalizeResetTransitionPreviousBundleName, "preview")
        XCTAssertFalse(resetImplementation.finalizeResetTransitionIsInternal)
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 0)
    }

    func testLeavePreviewFromShakeMenuKeepsPreviewGuardUntilAppReady() {
        let resetPlugin = ResetTestableCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetImplementation.currentBundleValue = BundleInfo(
            id: "preview-id",
            version: "preview",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "preview"
        )
        resetImplementation.previewFallbackBundleValue = BundleInfo(
            id: "fallback-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "fallback"
        )
        resetImplementation.previewSession = true

        resetPlugin.implementation = resetImplementation
        resetPlugin.previewSessionEnabled = true

        XCTAssertTrue(resetPlugin.leavePreviewSessionFromShakeMenu())
        XCTAssertFalse(resetPlugin.hasActivePreviewSession())
        XCTAssertTrue(resetImplementation.previewSession)
        XCTAssertEqual(resetImplementation.stagePreviewFallbackReloadCalls, 1)
        XCTAssertEqual(resetImplementation.stagedPreviewFallbackBundle?.getId(), "fallback-id")
        XCTAssertTrue(resetImplementation.finalizeResetTransitionCalled)
        XCTAssertEqual(resetImplementation.finalizeResetTransitionPreviousBundleName, "preview")
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 0)
        XCTAssertNil(resetImplementation.lastPreviewFallbackBundle)
        XCTAssertGreaterThan(resetImplementation.setPreviewFallbackBundleCalls, 0)
    }

    func testPreviewMenuListsStoredPreviewsAndCleansMissingBundles() throws {
        let previewsKey = "CapacitorUpdater.previewSessions"
        UserDefaults.standard.removeObject(forKey: previewsKey)
        defer {
            UserDefaults.standard.removeObject(forKey: previewsKey)
        }

        let previewPlugin = TestableCapacitorUpdaterPlugin()
        let previewImplementation = ResetTrackingCapgoUpdater()
        let current = BundleInfo(
            id: "preview-current",
            version: "2.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "current"
        )
        let other = BundleInfo(
            id: "preview-other",
            version: "1.5.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "other"
        )

        previewImplementation.currentBundleValue = current
        previewImplementation.listedBundles = [current, other]
        previewPlugin.implementation = previewImplementation
        previewPlugin.previewSessionEnabled = true

        UserDefaults.standard.set([
            "preview-current": [
                "name": "Current preview",
                "source": "qr",
                "createdAt": "2026-01-01T00:00:00.000Z",
                "updatedAt": "2026-01-02T00:00:00.000Z",
                "lastUsedAt": "2026-01-03T00:00:00.000Z"
            ],
            "preview-other": [
                "name": "Other preview",
                "createdAt": "2026-01-01T00:00:00.000Z",
                "updatedAt": "2026-01-01T00:00:00.000Z",
                "lastUsedAt": "2026-01-02T00:00:00.000Z"
            ],
            "missing-preview": [
                "name": "Missing preview",
                "lastUsedAt": "2026-01-04T00:00:00.000Z"
            ]
        ], forKey: previewsKey)

        let previews = previewPlugin.previewMenuPreviews()

        XCTAssertEqual(previews.count, 2)
        let first = try XCTUnwrap(previews.first)
        XCTAssertEqual(first["id"] as? String, "preview-current")
        XCTAssertEqual(first["name"] as? String, "Current preview")
        XCTAssertEqual(first["source"] as? String, "qr")
        XCTAssertEqual(first["isActive"] as? Bool, true)

        let second = try XCTUnwrap(previews.dropFirst().first)
        XCTAssertEqual(second["id"] as? String, "preview-other")
        XCTAssertEqual(second["isActive"] as? Bool, false)

        let savedSessions = try XCTUnwrap(UserDefaults.standard.dictionary(forKey: previewsKey))
        XCTAssertNil(savedSessions["missing-preview"])
    }
    #endif

    #if CAPGO_UPDATER_PREVIEW
    func testRestorePrePreviewNextBundleSkipsBelowNativeFloor() {
        let previewsKey = "CapacitorUpdater.previewPreviousNextBundle"
        let lowId = "below-floor-next"
        UserDefaults.standard.set(lowId, forKey: previewsKey)
        defer { UserDefaults.standard.removeObject(forKey: previewsKey) }

        let plugin = TestableCapacitorUpdaterPlugin()
        plugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        let updater = ResetTrackingCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        updater.listedBundles = [
            BundleInfo(id: lowId, version: "1.9.9", status: .SUCCESS, downloaded: Date(), checksum: "x")
        ]
        plugin.implementation = updater
        plugin.restorePreviewPreviousNextBundleForTesting()
        XCTAssertNil(updater.lastSetNextBundleId)
    }

    func testStartupPreviewFloorRejectionDeferredStatUsesLiveAppId() throws {
        let appIdKey = "CapacitorUpdater.previewPreviousAppId"
        let latestNativeKey = "LatestNativeBuildVersion"
        let sessionActiveKey = "CapacitorUpdater.previewSession"
        UserDefaults.standard.set("live.app", forKey: appIdKey)
        let priorNativeBuild = UserDefaults.standard.string(forKey: latestNativeKey)
        let priorPreviewSession = UserDefaults.standard.object(forKey: sessionActiveKey)
        UserDefaults.standard.set("2.0.0", forKey: latestNativeKey)
        UserDefaults.standard.set(true, forKey: sessionActiveKey)
        defer {
            UserDefaults.standard.removeObject(forKey: appIdKey)
            if let priorNativeBuild {
                UserDefaults.standard.set(priorNativeBuild, forKey: latestNativeKey)
            } else {
                UserDefaults.standard.removeObject(forKey: latestNativeKey)
            }
            if let priorPreviewSession {
                UserDefaults.standard.set(priorPreviewSession, forKey: sessionActiveKey)
            } else {
                UserDefaults.standard.removeObject(forKey: sessionActiveKey)
            }
        }

        let belowFloor = BundleInfo(
            id: "below-floor",
            version: "1.9.9",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "x"
        )

        let pluginDisabledStats = TestableCapacitorUpdaterPlugin()
        pluginDisabledStats.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        let updaterDisabledStats = HealthStatsCapgoUpdater()
        updaterDisabledStats.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        updaterDisabledStats.builtinMinimum = true
        updaterDisabledStats.versionBuild = "2.0.0"
        updaterDisabledStats.appId = "preview.app"
        updaterDisabledStats.statsUrl = ""
        updaterDisabledStats.currentBundleValue = belowFloor
        pluginDisabledStats.implementation = updaterDisabledStats
        pluginDisabledStats.previewSessionEnabled = true
        updaterDisabledStats.previewSession = true

        _ = pluginDisabledStats.resetStartupBundleAndReportAppLaunchStartForTesting(
            resetWhenUpdate: false,
            nativeBuildVersionChanged: false
        )
        XCTAssertEqual(updaterDisabledStats.statCount("version_below_native"), 0)
        updaterDisabledStats.statsUrl = "https://example.com/stats"
        updaterDisabledStats.flushPendingVersionBelowNativeStat()
        XCTAssertEqual(updaterDisabledStats.statCount("version_below_native"), 0)

        UserDefaults.standard.set("live.app", forKey: appIdKey)
        UserDefaults.standard.set(true, forKey: sessionActiveKey)

        let plugin = TestableCapacitorUpdaterPlugin()
        plugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        let updater = HealthStatsCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        updater.appId = "preview.app"
        updater.statsUrl = "https://example.com/stats"
        updater.currentBundleValue = belowFloor
        plugin.implementation = updater
        plugin.previewSessionEnabled = true
        updater.previewSession = false

        _ = plugin.resetStartupBundleAndReportAppLaunchStartForTesting(
            resetWhenUpdate: false,
            nativeBuildVersionChanged: false
        )

        XCTAssertEqual(updater.statCount("version_below_native"), 1)
        XCTAssertEqual(updater.sentStatsAppIdOverrides.last.flatMap { $0 } ?? updater.appId, "live.app")
        XCTAssertFalse(plugin.previewSessionEnabled)
        XCTAssertFalse(updater.previewSession)
    }

    func testStartupFloorRejectionEndsPreviewBeforeBuiltinReset() throws {
        final class PreviewOrderUpdater: HealthStatsCapgoUpdater {
            var previewActiveWhenResetCalled: Bool?
            weak var plugin: TestableCapacitorUpdaterPlugin?

            override func resetRejectedStartupBundle() {
                previewActiveWhenResetCalled = plugin?.previewSessionEnabled
                super.resetRejectedStartupBundle()
                currentBundleValue = BundleInfo(
                    id: BundleInfo.ID_BUILTIN,
                    version: "builtin",
                    status: .SUCCESS,
                    downloaded: BundleInfo.DOWNLOADED_BUILTIN,
                    checksum: "builtin"
                )
            }
        }

        let latestNativeKey = "LatestNativeBuildVersion"
        let sessionActiveKey = "CapacitorUpdater.previewSession"
        UserDefaults.standard.set("2.0.0", forKey: latestNativeKey)
        UserDefaults.standard.set(true, forKey: sessionActiveKey)
        defer {
            UserDefaults.standard.removeObject(forKey: latestNativeKey)
            UserDefaults.standard.removeObject(forKey: sessionActiveKey)
        }

        let belowFloor = BundleInfo(
            id: "below-floor",
            version: "1.9.9",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "x"
        )
        let plugin = TestableCapacitorUpdaterPlugin()
        plugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        let updater = PreviewOrderUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        updater.statsUrl = "https://example.com/stats"
        updater.currentBundleValue = belowFloor
        plugin.implementation = updater
        plugin.previewSessionEnabled = true
        updater.previewSession = true
        updater.plugin = plugin

        _ = plugin.resetStartupBundleAndReportAppLaunchStartForTesting(
            resetWhenUpdate: false,
            nativeBuildVersionChanged: false
        )

        XCTAssertEqual(updater.previewActiveWhenResetCalled, false)
        XCTAssertFalse(plugin.previewSessionEnabled)
        XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
    }

    func testStartupFloorRejectionRestoresShakeMenuAndPrePreviewQueue() throws {
        let shakeKey = "CapacitorUpdater.previewPreviousShakeMenu"
        let channelKey = "CapacitorUpdater.previewPreviousShakeChannelSelector"
        let nextKey = "CapacitorUpdater.previewPreviousNextBundle"
        let fallbackKey = "previewFallbackVersion"
        let latestNativeKey = "LatestNativeBuildVersion"
        let validNextId = "valid-next"
        let suite = UUID().uuidString
        let channelRoot = FileManager.default.temporaryDirectory.appendingPathComponent(suite)
        try FileManager.default.createDirectory(at: channelRoot, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: channelRoot) }
        let priorNativeBuild = UserDefaults.standard.string(forKey: latestNativeKey)
        UserDefaults.standard.set("2.0.0", forKey: latestNativeKey)
        UserDefaults.standard.set(true, forKey: shakeKey)
        UserDefaults.standard.set(true, forKey: channelKey)
        UserDefaults.standard.set(validNextId, forKey: nextKey)
        UserDefaults.standard.set("stale-fallback", forKey: fallbackKey)
        defer {
            UserDefaults.standard.removeObject(forKey: shakeKey)
            UserDefaults.standard.removeObject(forKey: channelKey)
            UserDefaults.standard.removeObject(forKey: nextKey)
            UserDefaults.standard.removeObject(forKey: fallbackKey)
            if let priorNativeBuild {
                UserDefaults.standard.set(priorNativeBuild, forKey: latestNativeKey)
            } else {
                UserDefaults.standard.removeObject(forKey: latestNativeKey)
            }
        }

        let plugin = TestableCapacitorUpdaterPlugin()
        plugin.channelStateURLForTesting = channelRoot.appendingPathComponent("state")
        plugin.channelSnapshotURLForTesting = channelRoot.appendingPathComponent("snapshot")
        plugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        let updater = ResetTrackingCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        updater.listedBundles = [
            BundleInfo(id: validNextId, version: "2.1.0", status: .SUCCESS, downloaded: Date(), checksum: "x")
        ]
        plugin.implementation = updater
        plugin.previewSessionEnabled = true
        updater.previewSession = true

        plugin.endActivePreviewSessionForStartupFloorRejectionForTesting()

        XCTAssertTrue(plugin.shakeMenuEnabled)
        XCTAssertTrue(plugin.shakeChannelSelectorEnabled)
        XCTAssertEqual(updater.lastSetNextBundleId, validNextId)
        XCTAssertNil(updater.lastPreviewFallbackBundle)
        XCTAssertFalse(plugin.previewSessionEnabled)
        XCTAssertFalse(updater.previewSession)
    }
    #endif

    #if !CAPGO_UPDATER_PREVIEW
    func testStrippedLegacyPreviewCleanupPreservesPreviewCatalog() {
        let sessionActiveKey = "CapacitorUpdater.previewSession"
        let previewsKey = "CapacitorUpdater.previewSessions"
        let catalogEntry = [
            "saved-preview": [
                "name": "Saved preview",
                "createdAt": "2026-01-01T00:00:00.000Z",
                "updatedAt": "2026-01-01T00:00:00.000Z",
                "lastUsedAt": "2026-01-02T00:00:00.000Z"
            ] as [String: Any]
        ] as [String: Any]
        UserDefaults.standard.set(true, forKey: sessionActiveKey)
        UserDefaults.standard.set(catalogEntry, forKey: previewsKey)
        defer {
            UserDefaults.standard.removeObject(forKey: sessionActiveKey)
            UserDefaults.standard.removeObject(forKey: previewsKey)
        }

        let plugin = TestableCapacitorUpdaterPlugin()
        plugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        let updater = ResetTrackingCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        updater.currentBundleValue = BundleInfo(
            id: "builtin",
            version: "builtin",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "builtin"
        )
        plugin.implementation = updater
        plugin.cleanupLegacySessionIfNeededForTesting()

        XCTAssertFalse(UserDefaults.standard.bool(forKey: sessionActiveKey))
        let saved = UserDefaults.standard.dictionary(forKey: previewsKey) as? [String: [String: Any]]
        XCTAssertEqual(saved?["saved-preview"]?["name"] as? String, "Saved preview")
    }
    #endif

    #if CAPGO_UPDATER_SHAKE_MENU
    func testNormalizeShakeMenuGestureSupportsThreeFingerPinch() {
        XCTAssertEqual(
            CapacitorUpdaterPlugin.normalizedShakeMenuGesture(nil),
            CapacitorUpdaterPlugin.shakeMenuGestureShake
        )
        XCTAssertEqual(
            CapacitorUpdaterPlugin.normalizedShakeMenuGesture("shake"),
            CapacitorUpdaterPlugin.shakeMenuGestureShake
        )
        XCTAssertEqual(
            CapacitorUpdaterPlugin.normalizedShakeMenuGesture("unknown"),
            CapacitorUpdaterPlugin.shakeMenuGestureShake
        )
        XCTAssertEqual(
            CapacitorUpdaterPlugin.normalizedShakeMenuGesture("threeFingerPinch"),
            CapacitorUpdaterPlugin.shakeMenuGestureThreeFingerPinch
        )
        XCTAssertTrue(CapacitorUpdaterPlugin.isSupportedShakeMenuGesture("shake"))
        XCTAssertTrue(CapacitorUpdaterPlugin.isSupportedShakeMenuGesture("threeFingerPinch"))
        XCTAssertFalse(CapacitorUpdaterPlugin.isSupportedShakeMenuGesture(" "))
        XCTAssertFalse(CapacitorUpdaterPlugin.isSupportedShakeMenuGesture("pinch"))
    }
    #endif

    func testResetToLastSuccessfulWithoutInstallableFallbackFallsBackToBuiltin() {
        let resetPlugin = ResetTestableCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetImplementation.fallbackBundleValue = BundleInfo(
            id: "fallback-id",
            version: "1.5.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "fallback"
        )
        resetImplementation.canSetResult = false

        resetPlugin.implementation = resetImplementation

        XCTAssertTrue(resetPlugin._reset(toLastSuccessful: true, usePendingBundle: false))
        XCTAssertEqual(resetImplementation.canSetCalls, 1)
        XCTAssertEqual(resetImplementation.setCalls, 0)
        XCTAssertFalse(resetImplementation.resetCalled)
        XCTAssertTrue(resetImplementation.prepareResetStateForTransitionCalled)
        XCTAssertTrue(resetImplementation.finalizeResetTransitionCalled)
        XCTAssertEqual(resetImplementation.finalizeResetTransitionPreviousBundleName, "1.0.0")
        XCTAssertFalse(resetImplementation.finalizeResetTransitionIsInternal)
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 0)
    }

    func testResetToLastSuccessfulRestoresStateWhenSwitchFails() {
        let resetPlugin = ResetTestableCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetImplementation.fallbackBundleValue = BundleInfo(
            id: "fallback-id",
            version: "1.5.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "fallback"
        )
        resetImplementation.setResult = false

        resetPlugin.implementation = resetImplementation

        XCTAssertFalse(resetPlugin._reset(toLastSuccessful: true, usePendingBundle: false))
        XCTAssertFalse(resetImplementation.resetCalled)
        XCTAssertTrue(resetImplementation.prepareResetStateForTransitionCalled)
        XCTAssertFalse(resetImplementation.finalizeResetTransitionCalled)
        XCTAssertEqual(resetImplementation.canSetCalls, 1)
        XCTAssertEqual(resetImplementation.setCalls, 1)
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 1)
        XCTAssertEqual(resetImplementation.restoredState?.currentBundlePath, resetImplementation.capturedState.currentBundlePath)
        XCTAssertEqual(resetImplementation.restoredState?.fallbackBundleId, resetImplementation.capturedState.fallbackBundleId)
        XCTAssertEqual(resetImplementation.restoredState?.nextBundleId, resetImplementation.capturedState.nextBundleId)
    }

    func testResetToLastSuccessfulRestoresStateWhenFallbackReloadFails() {
        let resetPlugin = SequenceReloadCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetPlugin.reloadResults = [false]
        resetImplementation.fallbackBundleValue = BundleInfo(
            id: "fallback-id",
            version: "1.5.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "fallback"
        )

        resetPlugin.implementation = resetImplementation

        XCTAssertFalse(resetPlugin._reset(toLastSuccessful: true, usePendingBundle: false))
        XCTAssertTrue(resetImplementation.prepareResetStateForTransitionCalled)
        XCTAssertEqual(resetImplementation.prepareResetStateForTransitionCalls, 1)
        XCTAssertFalse(resetImplementation.finalizeResetTransitionCalled)
        XCTAssertEqual(resetImplementation.canSetCalls, 1)
        XCTAssertEqual(resetImplementation.setCalls, 1)
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 1)
        XCTAssertEqual(resetPlugin.restoreLiveBundleStateAfterFailedReloadCalls, 1)
        XCTAssertEqual(resetImplementation.restoredState?.currentBundlePath, resetImplementation.capturedState.currentBundlePath)
        XCTAssertEqual(resetImplementation.restoredState?.fallbackBundleId, resetImplementation.capturedState.fallbackBundleId)
        XCTAssertEqual(resetImplementation.restoredState?.nextBundleId, resetImplementation.capturedState.nextBundleId)
    }

    func testInternalResetToLastSuccessfulFallsBackToBuiltinWhenFallbackReloadFails() {
        let resetPlugin = SequenceReloadCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetPlugin.reloadResults = [false, true]
        resetImplementation.currentBundleValue = BundleInfo(
            id: "current-id",
            version: "2.0.0",
            status: .ERROR,
            downloaded: Date(),
            checksum: "abc123"
        )
        resetImplementation.fallbackBundleValue = BundleInfo(
            id: "fallback-id",
            version: "1.5.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "fallback"
        )

        resetPlugin.implementation = resetImplementation

        XCTAssertTrue(resetPlugin.performReset(toLastSuccessful: true, usePendingBundle: false, isInternal: true))
        XCTAssertTrue(resetImplementation.prepareResetStateForTransitionCalled)
        XCTAssertEqual(resetImplementation.prepareResetStateForTransitionCalls, 2)
        XCTAssertTrue(resetImplementation.finalizeResetTransitionCalled)
        XCTAssertEqual(resetImplementation.finalizeResetTransitionCalls, 1)
        XCTAssertEqual(resetImplementation.finalizeResetTransitionPreviousBundleName, "2.0.0")
        XCTAssertTrue(resetImplementation.finalizeResetTransitionIsInternal)
        XCTAssertEqual(resetImplementation.canSetCalls, 1)
        XCTAssertEqual(resetImplementation.setCalls, 1)
        XCTAssertEqual(resetImplementation.restoreResetStateCalls, 0)
        XCTAssertEqual(resetPlugin.restoreLiveBundleStateAfterFailedReloadCalls, 0)
    }

    func testFinalizePendingReloadPreservesSuccessfulBundleStatus() {
        let updater = PendingReloadFinalizeCapgoUpdater()
        let successfulBundle = BundleInfo(
            id: "pending-id",
            version: "2.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "pending"
        )
        let pendingBundle = BundleInfo(
            id: "pending-id",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "pending"
        )
        updater.bundleInfos["pending-id"] = successfulBundle

        updater.finalizePendingReload(bundle: pendingBundle, previousBundleName: "1.0.0")

        XCTAssertEqual(updater.bundleInfos["pending-id"]?.getStatus(), BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(updater.lastStatsAction, "set")
        XCTAssertEqual(updater.lastStatsVersionName, "2.0.0")
        XCTAssertEqual(updater.lastStatsOldVersionName, "1.0.0")
    }

    func testReloadRestoresStateWhenPendingApplyReloadFails() throws {
        let reloadPlugin = ReloadFailureCapacitorUpdaterPlugin()
        let reloadImplementation = ResetTrackingCapgoUpdater()
        var rejected = false

        reloadImplementation.nextBundleValue = BundleInfo(
            id: "pending-id",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "pending"
        )
        reloadPlugin.implementation = reloadImplementation

        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "reload-test",
            options: [:],
            success: { _, _ in
                XCTFail("reload should reject when the pending apply reload fails")
            },
            error: { _ in
                rejected = true
            }
        ))

        reloadPlugin.reload(call)

        XCTAssertTrue(rejected)
        XCTAssertEqual(reloadImplementation.setCalls, 0)
        XCTAssertEqual(reloadImplementation.stagePendingReloadCalls, 1)
        XCTAssertEqual(reloadImplementation.finalizePendingReloadCalls, 0)
        XCTAssertEqual(reloadImplementation.restoreResetStateCalls, 1)
        XCTAssertEqual(reloadPlugin.restoreLiveBundleStateAfterFailedReloadCalls, 1)
        XCTAssertEqual(reloadImplementation.restoredState?.currentBundlePath, reloadImplementation.capturedState.currentBundlePath)
        XCTAssertEqual(reloadImplementation.restoredState?.fallbackBundleId, reloadImplementation.capturedState.fallbackBundleId)
        XCTAssertEqual(reloadImplementation.restoredState?.nextBundleId, reloadImplementation.capturedState.nextBundleId)
    }

    func testReloadFinalizesPendingBundleSideEffectsAfterSuccess() throws {
        let reloadPlugin = ReloadBypassCapacitorUpdaterPlugin()
        let reloadImplementation = ResetTrackingCapgoUpdater()

        reloadImplementation.nextBundleValue = BundleInfo(
            id: "pending-id",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "pending"
        )
        reloadPlugin.implementation = reloadImplementation

        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "reload-success-test",
            options: [:],
            success: { _, _ in },
            error: { _ in
                XCTFail("reload should resolve when the pending bundle reload succeeds")
            }
        ))

        reloadPlugin.reload(call)

        XCTAssertEqual(reloadImplementation.setCalls, 0)
        XCTAssertEqual(reloadImplementation.stagePendingReloadCalls, 1)
        XCTAssertEqual(reloadImplementation.finalizePendingReloadCalls, 1)
        XCTAssertEqual(reloadImplementation.finalizePendingReloadPreviousBundleName, "1.0.0")
        XCTAssertEqual(reloadImplementation.finalizedPendingReloadBundle?.getId(), "pending-id")
    }

    func testReloadRestoresStateWhenBuiltinPendingReloadFails() throws {
        let reloadPlugin = ReloadFailureCapacitorUpdaterPlugin()
        let reloadImplementation = ResetTrackingCapgoUpdater()
        var rejected = false

        reloadImplementation.nextBundleValue = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "builtin",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: "builtin"
        )
        reloadPlugin.implementation = reloadImplementation

        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "reload-builtin-test",
            options: [:],
            success: { _, _ in
                XCTFail("reload should reject when the builtin pending reload fails")
            },
            error: { _ in
                rejected = true
            }
        ))

        reloadPlugin.reload(call)

        XCTAssertTrue(rejected)
        XCTAssertEqual(reloadImplementation.setCalls, 0)
        XCTAssertEqual(reloadImplementation.stagePendingReloadCalls, 0)
        XCTAssertEqual(reloadImplementation.finalizePendingReloadCalls, 0)
        XCTAssertTrue(reloadImplementation.prepareResetStateForTransitionCalled)
        XCTAssertFalse(reloadImplementation.finalizeResetTransitionCalled)
        XCTAssertEqual(reloadImplementation.restoreResetStateCalls, 1)
        XCTAssertEqual(reloadPlugin.restoreLiveBundleStateAfterFailedReloadCalls, 1)
        XCTAssertEqual(reloadImplementation.restoredState?.currentBundlePath, reloadImplementation.capturedState.currentBundlePath)
        XCTAssertEqual(reloadImplementation.restoredState?.fallbackBundleId, reloadImplementation.capturedState.fallbackBundleId)
        XCTAssertEqual(reloadImplementation.restoredState?.nextBundleId, reloadImplementation.capturedState.nextBundleId)
    }

    func testOnLaunchCompletionConsumesWindowAfterFirstCycle() {
        let current = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )

        plugin.configureDirectUpdateModeForTesting("onLaunch")

        XCTAssertTrue(plugin.shouldUseDirectUpdateForTesting())
        XCTAssertFalse(plugin.hasConsumedOnLaunchDirectUpdateForTesting)

        plugin.endBackGroundTaskWithNotif(
            msg: "No need to update",
            latestVersionName: current.getVersionName(),
            current: current,
            error: false,
            plannedDirectUpdate: true
        )

        XCTAssertTrue(plugin.hasConsumedOnLaunchDirectUpdateForTesting)
        XCTAssertFalse(plugin.shouldUseDirectUpdateForTesting())
    }

    func testOnLaunchFreshDownloadConsumesWindowBeforeDownloadStarts() {
        let downloadStarted = expectation(description: "fresh download started")
        let current = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )
        let latest = AppVersion()
        latest.version = "2.0.0"
        latest.url = "https://example.com/update.zip"
        latest.checksum = "abc123"

        let freshDownloadImplementation = FreshDownloadCapgoUpdater()
        freshDownloadImplementation.currentBundleValue = current
        freshDownloadImplementation.latestResponse = latest

        plugin = TestableCapacitorUpdaterPlugin()
        plugin.implementation = freshDownloadImplementation
        plugin.configureDirectUpdateModeForTesting("onLaunch")
        plugin.setUpdateUrlForTesting("https://example.com/channel")

        XCTAssertTrue(plugin.shouldUseDirectUpdateForTesting())
        XCTAssertFalse(plugin.hasConsumedOnLaunchDirectUpdateForTesting)

        var consumedWhenDownloadStarted = false
        freshDownloadImplementation.onDownloadStart = {
            consumedWhenDownloadStarted = self.plugin.hasConsumedOnLaunchDirectUpdateForTesting
            downloadStarted.fulfill()
        }

        plugin.backgroundDownload()

        wait(for: [downloadStarted], timeout: 5.0)
        XCTAssertTrue(consumedWhenDownloadStarted)
        XCTAssertTrue(plugin.hasConsumedOnLaunchDirectUpdateForTesting)
        XCTAssertFalse(plugin.shouldUseDirectUpdateForTesting())
    }

    func testOnlyDownloadModeDownloadsWithoutSettingNextBundle() {
        let (testPlugin, freshDownloadImplementation) = makeOnlyDownloadPlugin(downloaded: makeOnlyDownloadBundle())

        XCTAssertFalse(testPlugin.shouldUseDirectUpdateForTesting())

        testPlugin.backgroundDownload()

        assertOnlyDownloadLeavesUpdateManual(plugin: testPlugin, implementation: freshDownloadImplementation)
    }

    func testOnlyDownloadModeDoesNotSetExistingDownloadedBundleNext() {
        let (testPlugin, freshDownloadImplementation) = makeOnlyDownloadPlugin(existing: makeOnlyDownloadBundle())

        testPlugin.backgroundDownload()

        assertOnlyDownloadLeavesUpdateManual(plugin: testPlugin, implementation: freshDownloadImplementation)
    }

    func testOnlyDownloadModeBuiltinNotifiesUpdateAvailableWithoutSettingNextBundle() {
        let (testPlugin, freshDownloadImplementation) = makeOnlyDownloadPlugin()
        let latest = AppVersion()
        latest.version = "builtin"
        freshDownloadImplementation.latestResponse = latest

        testPlugin.backgroundDownload()

        assertOnlyDownloadLeavesUpdateManual(plugin: testPlugin, implementation: freshDownloadImplementation)
        let updateBundle = testPlugin.notifiedEventPayloads["updateAvailable"]?["bundle"] as? [String: String]
        XCTAssertEqual(updateBundle?["id"], BundleInfo.ID_BUILTIN)
    }

    private func assertBackgroundCheckDeliversEventWhenSupersededAtNotifyAdmission(
        autoUpdateMode: String,
        updater: FreshDownloadCapgoUpdater,
        admittedEventName: String,
        afterRun: ((TestableCapacitorUpdaterPlugin) -> Void)? = nil,
        file: StaticString = #file,
        line: UInt = #line
    ) {
        let notifyAdmissionReached = OnceSignal()
        let releaseNotifyAdmission = OnceSignal()
        let notified = expectation(description: "\(admittedEventName) notified")
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(autoUpdateMode)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        testPlugin.backgroundCheckNotifyAdmissionCheckpointForTesting = { eventName, _ in
            guard eventName == admittedEventName else { return }
            if notifyAdmissionReached.signal() {
                _ = releaseNotifyAdmission.wait(timeout: .now() + 5.0)
            }
        }
        testPlugin.onNotifyListeners = { eventName, _ in
            if eventName == admittedEventName {
                notified.fulfill()
            }
        }

        let firstDone = expectation(description: "first background check finished")
        DispatchQueue.global(qos: .userInitiated).async {
            testPlugin.backgroundDownload()
            firstDone.fulfill()
        }
        XCTAssertEqual(notifyAdmissionReached.wait(timeout: .now() + 5.0), .success, file: file, line: line)
        testPlugin.simulateTimedOutDownloadInProgressForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        XCTAssertTrue(releaseNotifyAdmission.signal(), file: file, line: line)
        wait(for: [notified], timeout: 5.0)
        wait(for: [firstDone], timeout: 5.0)
        XCTAssertEqual(
            testPlugin.notifiedEventNames.filter { $0 == admittedEventName }.count,
            1,
            file: file,
            line: line
        )
        afterRun?(testPlugin)
    }

    func testOnlyDownloadBuiltinUpdateAvailableDeliveredWhenCheckGenerationSupersededAtNotify() {
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        let latest = AppVersion()
        latest.version = "builtin"
        updater.latestResponse = latest
        assertBackgroundCheckDeliversEventWhenSupersededAtNotifyAdmission(
            autoUpdateMode: "onlyDownload",
            updater: updater,
            admittedEventName: "updateAvailable"
        )
    }

    func testOnlyDownloadOtaUpdateAvailableDeliveredWhenCheckGenerationSupersededAtNotify() {
        let downloaded = makeOnlyDownloadBundle()
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        updater.latestResponse = makeOnlyDownloadLatest()
        updater.existingBundleValue = downloaded
        assertBackgroundCheckDeliversEventWhenSupersededAtNotifyAdmission(
            autoUpdateMode: "onlyDownload",
            updater: updater,
            admittedEventName: "updateAvailable"
        )
    }

    func testNoNeedUpdateNotRetainedWhenCheckGenerationSupersededBeforeNotify() {
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "builtin",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: "builtin"
        )
        let latest = AppVersion()
        latest.version = "builtin"
        updater.latestResponse = latest
        assertBackgroundCheckDeliversEventWhenSupersededAtNotifyAdmission(
            autoUpdateMode: "atBackground",
            updater: updater,
            admittedEventName: "noNeedUpdate"
        ) { testPlugin in
            XCTAssertNil(testPlugin.retainedNamedEventStore["noNeedUpdate"])
            let updaterPayloads = CapacitorUpdaterPlugin.retainedUpdaterEventPayloads(
                from: testPlugin.retainedEventArguments?.object(forKey: CapacitorUpdaterPlugin.updaterEvent) as Any
            ) ?? []
            XCTAssertEqual(
                CapacitorUpdaterPlugin.retainedUpdaterEventPayloadsRemovingNoNeedUpdate(updaterPayloads).count,
                updaterPayloads.count
            )
        }
    }

    private func runSupersededVerifiedAtBackgroundCheckRace(
        file: StaticString = #file,
        line: UInt = #line
    ) -> (TestableCapacitorUpdaterPlugin, FreshDownloadCapgoUpdater, String) {
        let firstCheckEntered = OnceSignal()
        let releaseFirstCheck = OnceSignal()
        let updateAvailable = expectation(description: "updateAvailable notified")
        let downloaded = makeOnlyDownloadBundle()
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        updater.latestResponse = makeOnlyDownloadLatest()
        updater.existingBundleValue = downloaded
        let queuedId = downloaded.getId()
        var getLatestCalls = 0
        updater.onGetLatest = {
            getLatestCalls += 1
            if getLatestCalls == 1 {
                if firstCheckEntered.signal() {
                    _ = releaseFirstCheck.wait(timeout: .now() + 5.0)
                }
            }
        }

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        testPlugin.onNotifyListeners = { eventName, _ in
            if eventName == "updateAvailable" {
                updateAvailable.fulfill()
            }
        }

        let firstDone = expectation(description: "first background check finished")
        DispatchQueue.global(qos: .userInitiated).async {
            testPlugin.backgroundDownload()
            firstDone.fulfill()
        }
        XCTAssertEqual(firstCheckEntered.wait(timeout: .now() + 5.0), .success, file: file, line: line)
        testPlugin.simulateTimedOutDownloadInProgressForTesting()
        DispatchQueue.global(qos: .userInitiated).async {
            _ = testPlugin.backgroundDownload()
        }
        wait(for: [updateAvailable], timeout: 5.0)
        XCTAssertTrue(releaseFirstCheck.signal(), file: file, line: line)
        wait(for: [firstDone], timeout: 5.0)
        return (testPlugin, updater, queuedId)
    }

    func testAtBackgroundVerifiedUpdateAvailableWhenQueueSupersededBeforeWrite() {
        let (testPlugin, updater, queuedId) = runSupersededVerifiedAtBackgroundCheckRace()
        XCTAssertEqual(updater.lastSetNextBundleId, queuedId)
        XCTAssertEqual(testPlugin.notifiedEventNames.filter { $0 == "updateAvailable" }.count, 1)
        XCTAssertEqual(updater.lastSetNextBundleId, queuedId)
        XCTAssertEqual(testPlugin.notifiedEventNames.filter { $0 == "updateAvailable" }.count, 1)
        XCTAssertEqual(testPlugin.notifiedEventNames.filter { $0 == "noNeedUpdate" }.count, 0)
    }

    func testAtBackgroundVerifiedUpdateQueuedWhenReplacementCheckFailsBeforeOffer() {
        let firstCheckEntered = OnceSignal()
        let releaseFirstCheckAfterSupersedingFailed = OnceSignal()
        let updateAvailable = expectation(description: "updateAvailable notified")
        let downloaded = makeOnlyDownloadBundle()
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        updater.latestResponse = makeOnlyDownloadLatest()
        updater.existingBundleValue = downloaded
        let queuedId = downloaded.getId()
        var getLatestCalls = 0
        let failedResponse = AppVersion()
        failedResponse.error = "network down"
        updater.onGetLatest = {
            getLatestCalls += 1
            if getLatestCalls == 1 {
                if firstCheckEntered.signal() {
                    _ = releaseFirstCheckAfterSupersedingFailed.wait(timeout: .now() + 5.0)
                }
            } else {
                XCTAssertTrue(releaseFirstCheckAfterSupersedingFailed.signal())
            }
        }

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        testPlugin.onNotifyListeners = { eventName, _ in
            if eventName == "updateAvailable" {
                updateAvailable.fulfill()
            }
        }

        let firstDone = expectation(description: "first background check finished")
        DispatchQueue.global(qos: .userInitiated).async {
            testPlugin.backgroundDownload()
            firstDone.fulfill()
        }
        XCTAssertEqual(firstCheckEntered.wait(timeout: .now() + 5.0), .success)
        testPlugin.simulateTimedOutDownloadInProgressForTesting()
        updater.latestResponse = failedResponse
        DispatchQueue.global(qos: .userInitiated).async {
            _ = testPlugin.backgroundDownload()
        }
        wait(for: [updateAvailable], timeout: 5.0)
        wait(for: [firstDone], timeout: 5.0)
        XCTAssertEqual(updater.lastSetNextBundleId, queuedId)
        XCTAssertEqual(testPlugin.notifiedEventNames.filter { $0 == "updateAvailable" }.count, 1)
        XCTAssertEqual(testPlugin.notifiedEventNames.filter { $0 == "noNeedUpdate" }.count, 0)
    }

    func testSupersededHandoffIdleFlushEmitsSingleUpdateAvailable() {
        let handoffBundle = makeOnlyDownloadBundle(id: "handoff-id", version: "2.0.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        updater.downloadedBundleValue = handoffBundle
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        let staleAdmission = testPlugin.captureBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.recordAndNotifySupersededVerifiedBundleHandoffForTesting(
            handoffBundle,
            admittedBackgroundCheckGeneration: staleAdmission
        )
        XCTAssertEqual(updater.lastSetNextBundleId, handoffBundle.getId())
        XCTAssertEqual(testPlugin.notifiedEventNames.filter { $0 == "updateAvailable" }.count, 1)
    }

    func testVerifiedHandoffDiscardedAfterNewerBackgroundCheckCommittedDifferentBundle() {
        let handoffBundle = makeOnlyDownloadBundle(id: "handoff-id", version: "2.0.0")
        let committedBundle = makeOnlyDownloadBundle(id: "committed-id", version: "2.0.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.recordBackgroundCheckInstallSelectionCommittedForTesting(
            generation: 2,
            bundleId: committedBundle.getId()
        )
        XCTAssertFalse(
            testPlugin.attemptQueueVerifiedHandoffBundleForTesting(
                handoffBundle,
                admittedBackgroundCheckGeneration: 1
            )
        )
        XCTAssertNil(updater.lastSetNextBundleId)
    }

    func testSupersededHandoffStoresAdmittedGenerationNotReplacementGeneration() {
        let handoffBundle = makeOnlyDownloadBundle(id: "handoff-id", version: "2.0.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        updater.setNextBundleSucceeds = false
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.simulateTimedOutDownloadInProgressForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        XCTAssertFalse(
            testPlugin.recordSupersededVerifiedBundleHandoffForTesting(
                handoffBundle,
                admittedBackgroundCheckGeneration: 1
            )
        )
        XCTAssertEqual(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting(), 1)
    }

    func testRejectedHandoffDoesNotStorePendingWhenNewerSelectionCommitted() {
        let handoffBundle = makeOnlyDownloadBundle(id: "handoff-id", version: "2.0.0")
        let committedBundle = makeOnlyDownloadBundle(id: "committed-id", version: "2.0.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.recordBackgroundCheckInstallSelectionCommittedForTesting(
            generation: 2,
            bundleId: committedBundle.getId()
        )
        XCTAssertFalse(
            testPlugin.recordSupersededVerifiedBundleHandoffForTesting(
                handoffBundle,
                admittedBackgroundCheckGeneration: 1
            )
        )
        XCTAssertNil(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting())
    }

    func testPublishInstallMarkerClearsNextBeforeHandoffCanQueue() {
        let queued = makeOnlyDownloadBundle(id: "queued-id", version: "2.0.0")
        let handoffBundle = makeOnlyDownloadBundle(id: "handoff-id", version: "2.0.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        updater.nextBundleValue = queued
        updater.lastSetNextBundleId = queued.getId()
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.publishSuccessfulBackgroundInstallSelectionClearingNextForTesting(
            bundleId: BundleInfo.ID_BUILTIN,
            admittedBackgroundCheckGeneration: 2,
            stagedQueueGeneration: 0
        )
        XCTAssertNil(updater.lastSetNextBundleId)
        XCTAssertNil(updater.nextBundleValue)
        XCTAssertFalse(
            testPlugin.attemptQueueVerifiedHandoffBundleForTesting(
                handoffBundle,
                admittedBackgroundCheckGeneration: 1
            )
        )
    }

    func testLateHandoffRejectedAfterSuccessfulNoOfferCompletion() {
        let olderHandoffBundle = makeOnlyDownloadBundle(id: "older-handoff-id", version: "2.0.0")
        let newerHandoffBundle = makeOnlyDownloadBundle(id: "newer-handoff-id", version: "2.1.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        updater.downloadedBundleValue = newerHandoffBundle
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.simulateTimedOutDownloadInProgressForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        // Generation 2 completes with a successful no-offer (up-to-date) result.
        testPlugin.clearDownloadInProgressStateForTesting(
            forCheckGeneration: 2,
            discardOlderPendingHandoffOnSuccessfulNoOffer: true
        )
        // Older check 1 arriving late must be rejected by both record and disk-handoff queue paths.
        XCTAssertFalse(
            testPlugin.recordSupersededVerifiedBundleHandoffForTesting(
                olderHandoffBundle,
                admittedBackgroundCheckGeneration: 1
            )
        )
        XCTAssertNil(updater.lastSetNextBundleId)
        XCTAssertNil(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting())
        XCTAssertFalse(
            testPlugin.attemptQueueVerifiedHandoffBundleForTesting(
                olderHandoffBundle,
                admittedBackgroundCheckGeneration: 1
            )
        )
        XCTAssertNil(updater.lastSetNextBundleId)
        // Newer check 3 can still hand off for recovery when check 4 fails without a no-offer completion.
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        XCTAssertTrue(
            testPlugin.attemptQueueVerifiedHandoffBundleForTesting(
                newerHandoffBundle,
                admittedBackgroundCheckGeneration: 3
            )
        )
        XCTAssertEqual(updater.lastSetNextBundleId, newerHandoffBundle.getId())
        XCTAssertEqual(updater.getNextBundle()?.getId(), newerHandoffBundle.getId())
    }

    func testSuccessfulHandoffDoesNotClearNewerSuccessorPendingFallback() {
        let olderBundle = makeOnlyDownloadBundle(id: "older-id", version: "2.0.0")
        let newerFallback = makeOnlyDownloadBundle(id: "newer-fallback-id", version: "2.1.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.seedPendingVerifiedBundleHandoffForTesting(bundle: newerFallback, generation: 2)
        XCTAssertTrue(
            testPlugin.recordSupersededVerifiedBundleHandoffForTesting(
                olderBundle,
                admittedBackgroundCheckGeneration: 1
            )
        )
        XCTAssertEqual(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting(), 2)
    }

    func testSupersededFailedCheckCannotConsumeNewerRecoveryWork() {
        let handoffBundle = makeOnlyDownloadBundle(id: "handoff-id", version: "2.0.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        updater.downloadedBundleValue = handoffBundle
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.seedPendingVerifiedBundleHandoffForTesting(bundle: handoffBundle, generation: 1)
        // Check 2 failed after check 3 replaced it: it no longer owns recovery.
        XCTAssertFalse(
            testPlugin.flushPendingVerifiedBundleHandoffForOwningFailedCheckForTesting(admittedBackgroundCheckGeneration: 2)
        )
        XCTAssertNil(updater.lastSetNextBundleId)
        XCTAssertEqual(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting(), 1)
        // The current owner (check 3) may still drain it.
        XCTAssertTrue(
            testPlugin.flushPendingVerifiedBundleHandoffForOwningFailedCheckForTesting(admittedBackgroundCheckGeneration: 3)
        )
        XCTAssertEqual(updater.lastSetNextBundleId, handoffBundle.getId())
        XCTAssertEqual(updater.getNextBundle()?.getId(), handoffBundle.getId())
        XCTAssertNil(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting())
    }

    func testStaleHandoffReplayTokenDoesNotClearNewerRetainedNoNeedUpdate() {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        let retained = NSMutableDictionary()
        retained.setObject(["marker": "newer"], forKey: "noNeedUpdate" as NSString)
        testPlugin.retainedEventArguments = retained
        testPlugin.clearRetainedNoNeedUpdateReplayIfReplayTokenCurrentForTesting(1)
        XCTAssertNotNil(testPlugin.retainedEventArguments?.object(forKey: "noNeedUpdate"))
        testPlugin.clearRetainedNoNeedUpdateReplayIfReplayTokenCurrentForTesting(2)
        XCTAssertNil(testPlugin.retainedEventArguments?.object(forKey: "noNeedUpdate"))
    }

    func testFailedCheckDrainLosingOwnershipCannotQueueBeforeReplacementDecides() {
        let handoffBundle = makeOnlyDownloadBundle(id: "handoff-id", version: "2.0.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.simulateTimedOutDownloadInProgressForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        // Failed check 2 detached pending work while current, then replacement check 3 was admitted before the write.
        XCTAssertFalse(
            testPlugin.attemptQueueVerifiedHandoffBundleForTesting(
                handoffBundle,
                admittedBackgroundCheckGeneration: 1,
                ownerGeneration: 2
            )
        )
        XCTAssertNil(updater.lastSetNextBundleId)
        XCTAssertEqual(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting(), 1)
        // Replacement check 3 returns no offer: the stale bundle was never queued and its pending work is dropped.
        testPlugin.clearDownloadInProgressStateForTesting(
            forCheckGeneration: 3,
            discardOlderPendingHandoffOnSuccessfulNoOffer: true
        )
        XCTAssertNil(updater.lastSetNextBundleId)
        XCTAssertNil(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting())
    }

    func testSupersededDiskHandoffCannotQueueWhileReplacementUndecided() {
        let handoffBundle = makeOnlyDownloadBundle(id: "handoff-id", version: "2.0.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.simulateTimedOutDownloadInProgressForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        // Superseded check 1 matched a reusable verified disk bundle while replacement check 3 is still running.
        XCTAssertFalse(
            testPlugin.attemptQueueVerifiedHandoffBundleForTesting(
                handoffBundle,
                admittedBackgroundCheckGeneration: 1
            )
        )
        XCTAssertNil(updater.lastSetNextBundleId)
        XCTAssertEqual(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting(), 1)
        // Replacement check 3 returns no offer: the stale bundle was never queued and its pending work is dropped.
        testPlugin.clearDownloadInProgressStateForTesting(
            forCheckGeneration: 3,
            discardOlderPendingHandoffOnSuccessfulNoOffer: true
        )
        XCTAssertNil(updater.lastSetNextBundleId)
        XCTAssertNil(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting())
    }

    func testBypassedHandoffCommitRecordsSelectionMarkerAgainstOlderHandoff() {
        let olderBundleX = makeOnlyDownloadBundle(id: "bundle-x", version: "2.0.0")
        let newerBundleY = makeOnlyDownloadBundle(id: "bundle-y", version: "2.1.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        // Check 2 recovers by queueing Y with bypassBackgroundCheckGenerationGuard: true after check 3 failed.
        XCTAssertTrue(
            testPlugin.attemptQueueVerifiedHandoffBundleForTesting(
                newerBundleY,
                admittedBackgroundCheckGeneration: 2
            )
        )
        XCTAssertEqual(updater.lastSetNextBundleId, newerBundleY.getId())
        // Simulate set(Y) activating Y and clearing the queue.
        updater.currentBundleValue = newerBundleY
        updater.nextBundleValue = nil
        updater.lastSetNextBundleId = nil
        // Older check 1 must not supersede Y via its recorded selection marker.
        XCTAssertFalse(
            testPlugin.recordSupersededVerifiedBundleHandoffForTesting(
                olderBundleX,
                admittedBackgroundCheckGeneration: 1
            )
        )
        XCTAssertNil(updater.lastSetNextBundleId)
        XCTAssertNil(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting())
    }

    func testTimedOutReplacementStillBlocksBypassedHandoffUntilDecision() {
        let handoffBundle = makeOnlyDownloadBundle(id: "handoff-id", version: "2.0.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        // Replacement check 2 timed out (clearing downloadInProgress) without a takeover yet.
        testPlugin.simulateTimedOutAwaitingTakeoverForTesting()
        XCTAssertFalse(
            testPlugin.attemptQueueVerifiedHandoffBundleForTesting(
                handoffBundle,
                admittedBackgroundCheckGeneration: 1
            )
        )
        XCTAssertNil(updater.lastSetNextBundleId)
        XCTAssertEqual(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting(), 1)
        // When check 2 later completes with no offer, the deferred pending handoff is discarded.
        testPlugin.clearDownloadInProgressStateForTesting(
            forCheckGeneration: 2,
            discardOlderPendingHandoffOnSuccessfulNoOffer: true
        )
        XCTAssertNil(updater.lastSetNextBundleId)
        XCTAssertNil(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting())
    }

    func testInvalidUpdateUrlEarlyReturnDrainsPendingVerifiedHandoff() {
        let handoffBundle = makeOnlyDownloadBundle(id: "handoff-id", version: "2.0.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        updater.downloadedBundleValue = handoffBundle
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.setUpdateUrlForTesting("http://invalid host with spaces")
        testPlugin.seedPendingVerifiedBundleHandoffForTesting(bundle: handoffBundle, generation: 1)
        XCTAssertEqual(testPlugin.backgroundDownload(), .unavailable)
        XCTAssertEqual(updater.lastSetNextBundleId, handoffBundle.getId())
        XCTAssertEqual(updater.getNextBundle()?.getId(), handoffBundle.getId())
        XCTAssertNil(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting())
    }

    func testQueuedInstallSelectionGenerationDoesNotBlameNewerReplacementCheck() {
        let queuedBundle = makeOnlyDownloadBundle(id: "queued-id", version: "2.0.0")
        let fallbackBundle = makeOnlyDownloadBundle(id: "fallback-id", version: "2.1.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.recordBackgroundCheckInstallSelectionCommittedForTesting(
            generation: 1,
            bundleId: queuedBundle.getId()
        )
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        testPlugin.seedPendingVerifiedBundleHandoffForTesting(bundle: fallbackBundle, generation: 2)
        // Publishing the queued install uses check 1 (which selected queuedBundle), not check 3.
        let selectionGen = testPlugin.selectionGenerationForQueuedInstallForTesting(bundleId: queuedBundle.getId())
        XCTAssertEqual(selectionGen, 1)
        testPlugin.publishSuccessfulBackgroundInstallSelectionClearingNextForTesting(
            bundleId: queuedBundle.getId(),
            admittedBackgroundCheckGeneration: selectionGen,
            stagedQueueGeneration: 0
        )
        XCTAssertEqual(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting(), 2)
    }

    func testCommittedInstallClearsSupersededPendingHandoff() {
        let handoffBundle = makeOnlyDownloadBundle(id: "handoff-id", version: "2.0.0")
        let committedBundle = makeOnlyDownloadBundle(id: "committed-id", version: "2.0.0")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting("atBackground")
        testPlugin.seedPendingVerifiedBundleHandoffForTesting(bundle: handoffBundle, generation: 1)
        XCTAssertNotNil(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting())
        testPlugin.recordBackgroundCheckInstallSelectionCommittedForTesting(
            generation: 2,
            bundleId: committedBundle.getId()
        )
        testPlugin.flushPendingVerifiedBundleHandoffForTesting()
        XCTAssertNil(updater.lastSetNextBundleId)
        XCTAssertNil(testPlugin.pendingVerifiedBundleHandoffGenerationForTesting())
    }

    func testDiskHandoffLookupSkipsIncompleteWithoutDeleting() {
        let downloading = makeOnlyDownloadBundle(id: "downloading-id", status: .DOWNLOADING, checksum: "")
        let ready = makeOnlyDownloadBundle(id: "ready-id", checksum: "same-checksum")
        let updater = FreshDownloadCapgoUpdater()
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        updater.existingBundleValue = downloading
        updater.additionalVersionBundles = [ready]
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        let found = testPlugin.findReusableStoredBundleForTesting(
            version: "2.0.0",
            expectedZipChecksum: "same-checksum",
            cleanupIncomplete: false
        )
        XCTAssertEqual(found?.getId(), ready.getId())
        XCTAssertEqual(updater.deleteCalls, 0)
        XCTAssertEqual(
            testPlugin.findReusableStoredBundleForTesting(
                version: "2.0.0",
                expectedZipChecksum: "same-checksum",
                cleanupIncomplete: true
            )?.getId(),
            ready.getId()
        )
        XCTAssertEqual(updater.deleteCalls, 1)
        XCTAssertEqual(updater.lastDeletedId, downloading.getId())
    }

    #if CAPGO_UPDATER_PREVIEW
    private func assertFailedPreviewRollbackRestoresAppIdUnlessIdentityChanged(
        concurrentAppIdAfterStaging: String?,
        expectedAppId: String,
        file: StaticString = #file,
        line: UInt = #line
    ) {
        let plugin = TestableCapacitorUpdaterPlugin()
        plugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        let updater = FreshDownloadCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        updater.appId = "live.app"
        plugin.implementation = updater
        plugin.previewSessionEnabled = false
        updater.previewSession = false

        let rollbackResetState = updater.captureResetState()
        plugin.replaceAppIdentity("preview.app")
        plugin.previewSessionEnabled = true
        let postSelectionGeneration = plugin.captureAppIdentityGenerationForPreviewRollback()
        if let concurrentAppIdAfterStaging {
            plugin.replaceAppIdentity(concurrentAppIdAfterStaging)
        }

        plugin.revertFailedPreviewSelectionForTesting(
            previewSessionWasActive: false,
            resetState: rollbackResetState,
            appId: "live.app",
            stagedAppIdentityGeneration: postSelectionGeneration
        )
        XCTAssertEqual(updater.appId, expectedAppId, file: file, line: line)
    }

    func testFailedPreviewSelectionRollbackAppIdOwnership() {
        assertFailedPreviewRollbackRestoresAppIdUnlessIdentityChanged(
            concurrentAppIdAfterStaging: nil,
            expectedAppId: "live.app"
        )
        assertFailedPreviewRollbackRestoresAppIdUnlessIdentityChanged(
            concurrentAppIdAfterStaging: "concurrent.app",
            expectedAppId: "concurrent.app"
        )
    }

    func testFailedFirstPreviewEntryRevertClearsPreviewFallback() {
        let plugin = TestableCapacitorUpdaterPlugin()
        plugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        let updater = FreshDownloadCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        plugin.implementation = updater
        updater.previewFallbackId = "live-fallback"
        plugin.revertFailedPreviewSelectionForTesting(
            previewSessionWasActive: false,
            resetState: updater.captureResetState(),
            appId: updater.appId
        )
        XCTAssertNil(updater.previewFallbackId)
    }

    func testRevertFailedPreviewDoesNotReactivateWhenSessionEnded() {
        let sessionActiveKey = "CapacitorUpdater.previewSession"
        UserDefaults.standard.removeObject(forKey: sessionActiveKey)
        defer { UserDefaults.standard.removeObject(forKey: sessionActiveKey) }

        let plugin = TestableCapacitorUpdaterPlugin()
        plugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        let updater = FreshDownloadCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        plugin.implementation = updater
        plugin.previewSessionEnabled = false
        updater.previewSession = false
        let liveAppId = updater.appId
        plugin.revertFailedPreviewSelectionForTesting(
            previewSessionWasActive: true,
            resetState: updater.captureResetState(),
            appId: "preview-app-id-should-not-apply"
        )
        XCTAssertFalse(plugin.previewSessionEnabled)
        XCTAssertFalse(updater.previewSession)
        XCTAssertEqual(updater.appId, liveAppId)
    }

    func testPreviewIdentityStagingCapturesPreviousAppIdAtomically() {
        let plugin = TestableCapacitorUpdaterPlugin()
        plugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        let updater = FreshDownloadCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        updater.appId = "live.app"
        plugin.implementation = updater
        // An identity change after the early rollback snapshot but before staging must be the restore target.
        plugin.replaceAppIdentity("changed.app")
        let staged = plugin.stagePreviewIdentityCapturingPreviousAppId(from: ["appId": "preview.app"])
        XCTAssertEqual(staged.previousAppId, "changed.app")
        XCTAssertEqual(updater.appId, "preview.app")
        XCTAssertEqual(staged.stagedAppIdentityGeneration, plugin.captureAppIdentityGenerationForPreviewRollback())
    }

    func testPreviewStagingCapturesFreshTargetStatusUnderNextBundleLock() {
        final class TargetStatusCapgoUpdater: FreshDownloadCapgoUpdater {
            var targetBundle: BundleInfo!
            override func getBundleInfo(id: String?) -> BundleInfo {
                if id == targetBundle.getId() {
                    return targetBundle
                }
                return super.getBundleInfo(id: id)
            }
            override func stageBundleActivation(id: String) -> Bool {
                return id == targetBundle.getId()
            }
        }
        let plugin = TestableCapacitorUpdaterPlugin()
        plugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        let updater = TargetStatusCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        updater.currentBundleValue = makeOnlyDownloadBundle(
            id: "live-id",
            version: "1.0.0",
            status: .SUCCESS
        )
        updater.targetBundle = makeOnlyDownloadBundle(
            id: "preview-target-id",
            version: "2.0.0",
            status: .PENDING
        )
        plugin.implementation = updater
        // Even if an earlier candidate lookup saw SUCCESS, staging reads the live status under nextBundleLock.
        let capturedStatus = plugin.captureRollbackTargetStatusAndStageForTesting(id: "preview-target-id")
        XCTAssertEqual(capturedStatus, BundleStatus.PENDING.localizedString)
    }

    func testStagePreviewFallbackReloadAdvancesActiveBundleGeneration() {
        let plugin = TestableCapacitorUpdaterPlugin()
        plugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        let updater = ResetTrackingCapgoUpdater()
        let defaults = UserDefaults.standard
        let saved = defaults.object(forKey: updater.CAP_SERVER_PATH)
        defer { defaults.set(saved, forKey: updater.CAP_SERVER_PATH) }
        defaults.set("/existing/bundle", forKey: updater.CAP_SERVER_PATH)
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        plugin.implementation = updater
        let before = plugin.captureActiveBundleGenerationForPreviewRollback()
        let builtin = BundleInfo(id: BundleInfo.ID_BUILTIN, version: "", status: .SUCCESS, downloaded: "", checksum: "")
        XCTAssertTrue(plugin.stagePreviewFallbackReloadUnderNextBundleLock(bundle: builtin))
        let after = plugin.captureActiveBundleGenerationForPreviewRollback()
        XCTAssertEqual(after, before &+ 1)
        XCTAssertEqual(defaults.string(forKey: updater.CAP_SERVER_PATH), "/existing/bundle")
    }
    #endif

    func testOnlyDownloadModeBuiltinDoesNotNotifyWhenBuiltinIsCurrent() {
        let current = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "builtin",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: "builtin"
        )
        let (testPlugin, freshDownloadImplementation) = makeOnlyDownloadPlugin(current: current)
        let latest = AppVersion()
        latest.version = "builtin"
        freshDownloadImplementation.latestResponse = latest

        testPlugin.backgroundDownload()

        XCTAssertFalse(testPlugin.notifiedEventNames.contains("updateAvailable"))
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("noNeedUpdate"))
        XCTAssertEqual(freshDownloadImplementation.setNextBundleCalls, 0)
    }

    func testAtBackgroundModeBuiltinNotifiesNoNeedUpdateWhenBuiltinIsCurrent() {
        let current = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "builtin",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: "builtin"
        )
        let (testPlugin, freshDownloadImplementation) = makeAtBackgroundPlugin()
        freshDownloadImplementation.currentBundleValue = current
        let latest = AppVersion()
        latest.version = "builtin"
        freshDownloadImplementation.latestResponse = latest

        testPlugin.backgroundDownload()

        XCTAssertFalse(testPlugin.notifiedEventNames.contains("updateAvailable"))
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("noNeedUpdate"))
        XCTAssertEqual(freshDownloadImplementation.setNextBundleCalls, 1)
    }

    func testStaleDownloadingBundleIsRedownloadedInsteadOfQueued() {
        let stale = makeOnlyDownloadBundle(id: "stale-id", status: .DOWNLOADING, checksum: "")
        let downloaded = makeOnlyDownloadBundle(id: "fresh-id")
        let (testPlugin, implementation) = makeAtBackgroundPlugin(existing: stale, downloaded: downloaded)

        testPlugin.backgroundDownload()

        XCTAssertEqual(implementation.downloadCalls, 1)
        XCTAssertEqual(implementation.deleteCalls, 1)
        XCTAssertEqual(implementation.lastDeletedId, "stale-id")
        XCTAssertEqual(implementation.lastSetNextBundleId, "fresh-id")
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("updateAvailable"))
        XCTAssertFalse(testPlugin.notifiedEventNames.contains("downloadFailed"))
    }

    func testPendingExistingBundleIsReusedWithoutRedownload() {
        let existing = makeOnlyDownloadBundle()
        let (testPlugin, implementation) = makeAtBackgroundPlugin(existing: existing)

        testPlugin.backgroundDownload()

        XCTAssertEqual(implementation.downloadCalls, 0)
        XCTAssertEqual(implementation.deleteCalls, 0)
        XCTAssertEqual(implementation.setNextBundleCalls, 1)
        XCTAssertEqual(implementation.lastSetNextBundleId, existing.getId())
        XCTAssertFalse(testPlugin.notifiedEventNames.contains("downloadFailed"))
    }

    func testFailedSetNextBundleAfterDownloadNotifiesFailure() {
        let downloaded = makeOnlyDownloadBundle()
        let implementation = FreshDownloadCapgoUpdater()
        implementation.setNextBundleSucceeds = false
        let (testPlugin, _) = makeAtBackgroundPlugin(downloaded: downloaded, implementation: implementation)

        testPlugin.backgroundDownload()

        XCTAssertNil(implementation.getNextBundle())
        XCTAssertEqual(implementation.downloadCalls, 1)
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("downloadFailed"))
        XCTAssertTrue(implementation.sentStatsActions.contains("download_fail"))
    }

    func testNoNewVersionAvailableDoesNotNotifyDownloadFailed() {
        let current = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )
        let latest = AppVersion()
        latest.error = "no_new_version_available"
        latest.kind = "up_to_date"
        latest.message = "No new version available"
        latest.statusCode = 200

        let noUpdateImplementation = FreshDownloadCapgoUpdater()
        noUpdateImplementation.currentBundleValue = current
        noUpdateImplementation.latestResponse = latest

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = noUpdateImplementation
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        testPlugin.backgroundDownload()

        XCTAssertTrue(testPlugin.notifiedEventNames.contains("noNeedUpdate"))
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("updateCheckResult"))
        XCTAssertFalse(testPlugin.notifiedEventNames.contains("downloadFailed"))
        XCTAssertFalse(noUpdateImplementation.sentStatsActions.contains("download_fail"))
    }

    func testGetLatestRejectsLegacyErrorWithoutBackendKind() throws {
        let latest = AppVersion()
        latest.error = "no_new_version_available"
        latest.message = "No new version available"
        latest.statusCode = 200

        let noUpdateImplementation = FreshDownloadCapgoUpdater()
        noUpdateImplementation.latestResponse = latest

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = noUpdateImplementation
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        let rejected = expectation(description: "getLatest rejects legacy response without kind")
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "get-latest-legacy-error-test",
            options: [:],
            success: { _, _ in
                XCTFail("getLatest should reject legacy error responses without backend kind")
            },
            error: { error in
                XCTAssertEqual(error?.message, "no_new_version_available")
                rejected.fulfill()
            }
        ))

        testPlugin.getLatest(call)
        wait(for: [rejected], timeout: 10)
    }

    func testGetLatestRejectsFailedKindWithoutErrorMessage() throws {
        let latest = AppVersion()
        latest.kind = "failed"
        latest.statusCode = 500

        let failedImplementation = FreshDownloadCapgoUpdater()
        failedImplementation.latestResponse = latest

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = failedImplementation
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        let rejected = expectation(description: "getLatest rejects failed kind")
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "get-latest-failed-kind-test",
            options: [:],
            success: { _, _ in
                XCTFail("getLatest should reject failed kind responses")
            },
            error: { error in
                XCTAssertEqual(error?.message, "server did not provide a message")
                rejected.fulfill()
            }
        ))

        testPlugin.getLatest(call)
        wait(for: [rejected], timeout: 10)
    }

    func testGetLatestRejectsFailedErrorUsingBackendErrorCode() throws {
        let latest = AppVersion()
        latest.error = "response_error"
        latest.message = "Server returned an invalid response"
        latest.kind = "failed"
        latest.statusCode = 500

        let failedImplementation = FreshDownloadCapgoUpdater()
        failedImplementation.latestResponse = latest

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = failedImplementation
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        let rejected = expectation(description: "getLatest rejects failed error")
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "get-latest-failed-error-test",
            options: [:],
            success: { _, _ in
                XCTFail("getLatest should reject failed error responses")
            },
            error: { error in
                XCTAssertEqual(error?.message, "response_error")
                rejected.fulfill()
            }
        ))

        testPlugin.getLatest(call)
        wait(for: [rejected], timeout: 10)
    }

    func testGetLatestBreakingResponseNotifiesBreakingListeners() throws {
        let latest = AppVersion()
        latest.version = "2.0.0"
        latest.breaking = true
        latest.message = "store_update_required"
        latest.statusCode = 200

        let breakingImplementation = FreshDownloadCapgoUpdater()
        breakingImplementation.latestResponse = latest

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = breakingImplementation
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        let rejected = expectation(description: "getLatest rejects store update response")
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "get-latest-breaking-response-test",
            options: [:],
            success: { _, _ in
                XCTFail("getLatest should reject store update responses")
            },
            error: { error in
                XCTAssertEqual(error?.message, "store_update_required")
                rejected.fulfill()
            }
        ))

        testPlugin.getLatest(call)
        wait(for: [rejected], timeout: 10)

        XCTAssertTrue(testPlugin.notifiedEventNames.contains("breakingAvailable"))
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("majorAvailable"))
        XCTAssertEqual(testPlugin.notifiedEventPayloads["breakingAvailable"]?["version"] as? String, "2.0.0")
        XCTAssertEqual(testPlugin.notifiedEventPayloads["majorAvailable"]?["version"] as? String, "2.0.0")
    }

    func testGetLatestBreakingResponseWithoutVersionNotifiesCurrentBundleVersion() throws {
        let current = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )
        let latest = AppVersion()
        latest.error = "disable_auto_update_to_major"
        latest.kind = "blocked"
        latest.message = "Cannot upgrade major version"
        latest.statusCode = 200

        let breakingImplementation = FreshDownloadCapgoUpdater()
        breakingImplementation.currentBundleValue = current
        breakingImplementation.latestResponse = latest

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = breakingImplementation
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        let resolved = expectation(description: "getLatest resolves blocked breaking response")
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "get-latest-breaking-response-no-version-test",
            options: [:],
            success: { _, _ in
                resolved.fulfill()
            },
            error: { _ in
                XCTFail("getLatest should resolve blocked breaking responses")
            }
        ))

        testPlugin.getLatest(call)
        wait(for: [resolved], timeout: 10)

        XCTAssertTrue(testPlugin.notifiedEventNames.contains("breakingAvailable"))
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("majorAvailable"))
        XCTAssertEqual(testPlugin.notifiedEventPayloads["breakingAvailable"]?["version"] as? String, "1.0.0")
        XCTAssertEqual(testPlugin.notifiedEventPayloads["majorAvailable"]?["version"] as? String, "1.0.0")
    }

    func testBlockedUpdateCheckDoesNotNotifyDownloadFailed() {
        let current = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )
        let latest = AppVersion()
        latest.version = "2.0.0"
        latest.error = "disable_auto_update_to_major"
        latest.kind = "blocked"
        latest.message = "Cannot upgrade major version"
        latest.statusCode = 200

        let blockedImplementation = FreshDownloadCapgoUpdater()
        blockedImplementation.currentBundleValue = current
        blockedImplementation.latestResponse = latest

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = blockedImplementation
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        testPlugin.backgroundDownload()

        XCTAssertTrue(testPlugin.notifiedEventNames.contains("noNeedUpdate"))
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("updateCheckResult"))
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("breakingAvailable"))
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("majorAvailable"))
        XCTAssertEqual(testPlugin.notifiedEventPayloads["breakingAvailable"]?["version"] as? String, "2.0.0")
        XCTAssertEqual(testPlugin.notifiedEventPayloads["majorAvailable"]?["version"] as? String, "2.0.0")
        XCTAssertFalse(testPlugin.notifiedEventNames.contains("downloadFailed"))
        XCTAssertFalse(blockedImplementation.sentStatsActions.contains("download_fail"))
    }

    func testBlockedUpdateCheckResultIsRetainedForLateSubscribersWhenPeriodicChecksOff() throws {
        let current = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )
        let latest = AppVersion()
        latest.version = "2.0.0"
        latest.error = "disable_auto_update_to_major"
        latest.kind = "blocked"
        latest.message = "Cannot upgrade major version"
        latest.statusCode = 200

        let blockedImplementation = FreshDownloadCapgoUpdater()
        blockedImplementation.currentBundleValue = current
        blockedImplementation.latestResponse = latest

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.setPeriodCheckDelayForTesting(0)
        testPlugin.implementation = blockedImplementation
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        testPlugin.backgroundDownload()

        XCTAssertEqual(testPlugin.notifiedEventRetainValues["updateCheckResult"], true)
        XCTAssertEqual(testPlugin.notifiedEventRetainValues["noNeedUpdate"], true)
        XCTAssertEqual(
            testPlugin.notifiedEventPayloads["updateCheckResult"]?["kind"] as? String,
            "blocked"
        )
        let updateCheckIndex = try XCTUnwrap(testPlugin.notifiedEventNames.firstIndex(of: "updateCheckResult"))
        let noNeedUpdateIndex = try XCTUnwrap(testPlugin.notifiedEventNames.firstIndex(of: "noNeedUpdate"))
        XCTAssertLessThan(updateCheckIndex, noNeedUpdateIndex)
        guard let lateBlockedPayload = testPlugin.retainedNamedEventStore["updateCheckResult"] else {
            XCTFail("blocked updateCheckResult was not retained for a late listener")
            return
        }
        XCTAssertEqual(lateBlockedPayload["error"] as? String, "disable_auto_update_to_major")
        XCTAssertEqual(lateBlockedPayload["kind"] as? String, "blocked")
    }

    func testBreakingNoUrlUpdateCheckNotifiesBreakingListeners() {
        let current = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )
        let latest = AppVersion()
        latest.version = "2.0.0"
        latest.breaking = true
        latest.message = "store_update_required"
        latest.statusCode = 200

        let breakingImplementation = FreshDownloadCapgoUpdater()
        breakingImplementation.currentBundleValue = current
        breakingImplementation.latestResponse = latest

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = breakingImplementation
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        testPlugin.backgroundDownload()

        XCTAssertTrue(testPlugin.notifiedEventNames.contains("breakingAvailable"))
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("majorAvailable"))
        XCTAssertEqual(testPlugin.notifiedEventPayloads["breakingAvailable"]?["version"] as? String, "2.0.0")
        XCTAssertEqual(testPlugin.notifiedEventPayloads["majorAvailable"]?["version"] as? String, "2.0.0")
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("downloadFailed"))
        XCTAssertTrue(breakingImplementation.sentStatsActions.contains("download_fail"))
    }

    func testFailedUpdateCheckNotifiesDownloadFailed() {
        let current = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )
        let latest = AppVersion()
        latest.error = "response_error"
        latest.kind = "failed"
        latest.message = "Error getting Latest"
        latest.statusCode = 500

        let failedImplementation = FreshDownloadCapgoUpdater()
        failedImplementation.currentBundleValue = current
        failedImplementation.latestResponse = latest

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.implementation = failedImplementation
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        testPlugin.backgroundDownload()

        XCTAssertTrue(testPlugin.notifiedEventNames.contains("updateCheckResult"))
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("downloadFailed"))
        // A failed check downloaded nothing: report update_check_error, not download_fail.
        XCTAssertFalse(failedImplementation.sentStatsActions.contains("download_fail"))
        XCTAssertEqual(failedImplementation.sentStatsActions.filter { $0 == "update_check_error" }.count, 1)
        XCTAssertEqual(failedImplementation.lastStatsVersionName, "1.0.0")
        XCTAssertEqual(failedImplementation.lastStatsMetadata?["error"], "response_error")
        XCTAssertEqual(failedImplementation.lastStatsMetadata?["status_code"], "500")
        XCTAssertEqual(testPlugin.notifiedEventPayloads["noNeedUpdate"] as? [String: [String: String]], ["bundle": current.toJSON()])
    }

    func testRetainedUpdaterEventPayloadsMaterializesNSArray() {
        let noNeed: [String: Any] = ["type": "noNeedUpdate", "data": ["bundle": [:]]]
        let array = NSMutableArray(array: [noNeed])
        let payloads = CapacitorUpdaterPlugin.retainedUpdaterEventPayloads(from: array)
        XCTAssertEqual(payloads?.count, 1)
        XCTAssertTrue(CapacitorUpdaterPlugin.retainedPayloadIsUpdaterEventNoNeedUpdate(payloads?.first as Any))
    }

    func testRetainedUpdaterEventPayloadsRemoveOnlyNoNeedUpdateEntries() {
        let appReady: [String: Any] = ["type": "appReady", "data": ["status": "ok"]]
        let noNeed: [String: Any] = ["type": "noNeedUpdate", "data": ["bundle": [:]]]
        let setEvent: [String: Any] = ["type": "set", "data": [:]]
        let filtered = CapacitorUpdaterPlugin.retainedUpdaterEventPayloadsRemovingNoNeedUpdate([appReady, noNeed, setEvent])
        XCTAssertEqual(filtered.count, 2)
        XCTAssertTrue(CapacitorUpdaterPlugin.retainedPayloadIsUpdaterEventNoNeedUpdate(noNeed))
        XCTAssertFalse(CapacitorUpdaterPlugin.retainedPayloadIsUpdaterEventNoNeedUpdate(appReady))
    }

    func testRetainedUpdaterEventPayloadsRemoveOnlyUpdateCheckResultEntries() {
        let appReady: [String: Any] = ["type": "appReady", "data": ["status": "ok"]]
        let blocked: [String: Any] = ["type": "updateCheckResult", "data": ["kind": "blocked", "error": "old"]]
        let setEvent: [String: Any] = ["type": "set", "data": [:]]
        let filtered = CapacitorUpdaterPlugin.retainedUpdaterEventPayloadsRemovingUpdateCheckResult([appReady, blocked, setEvent])
        XCTAssertEqual(filtered.count, 2)
        XCTAssertTrue(CapacitorUpdaterPlugin.retainedPayloadIsUpdaterEventUpdateCheckResult(blocked))
    }

    func testRepeatedBlockedChecksCoalesceForwardedUpdateCheckResultOnUpdaterEvent() {
        let current = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )
        let firstBlocked = AppVersion()
        firstBlocked.version = "2.0.0"
        firstBlocked.error = "disable_auto_update_to_major"
        firstBlocked.kind = "blocked"
        firstBlocked.message = "Blocked first"
        firstBlocked.statusCode = 200

        let implementation = FreshDownloadCapgoUpdater()
        implementation.currentBundleValue = current
        implementation.latestResponse = firstBlocked

        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.setPeriodCheckDelayForTesting(0)
        testPlugin.implementation = implementation
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        testPlugin.backgroundDownload()

        let secondBlocked = AppVersion()
        secondBlocked.version = "3.0.0"
        secondBlocked.error = "disable_auto_update_to_minor"
        secondBlocked.kind = "blocked"
        secondBlocked.message = "Blocked second"
        secondBlocked.statusCode = 200
        implementation.latestResponse = secondBlocked
        testPlugin.backgroundDownload()

        let forwardedTypes = testPlugin.retainedUpdaterEventPayloadTypesForTesting()
            .filter { $0 == "updateCheckResult" }
        XCTAssertEqual(forwardedTypes.count, 1)

        let raw = testPlugin.retainedEventArguments?.object(forKey: CapacitorUpdaterPlugin.updaterEvent)
        let payloads = CapacitorUpdaterPlugin.retainedUpdaterEventPayloads(from: raw as Any) ?? []
        let blockedPayloads = payloads.compactMap { payload -> [String: Any]? in
            guard CapacitorUpdaterPlugin.retainedPayloadIsUpdaterEventUpdateCheckResult(payload),
                  let dict = payload as? [String: Any],
                  let data = dict["data"] as? [String: Any] else {
                return nil
            }
            return data
        }
        XCTAssertEqual(blockedPayloads.count, 1)
        XCTAssertEqual(blockedPayloads.first?["error"] as? String, "disable_auto_update_to_minor")
    }

    func testUpdateAvailableClearsRetainedNoNeedUpdateFromUpdaterEventArray() {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.seedRetainedUpdaterEventsForTesting([
            ["type": "noNeedUpdate", "data": ["bundle": [:]]],
            ["type": "appReady", "data": ["status": "ok"]]
        ])
        testPlugin.notifyListenersOnMainForTesting(
            "updateAvailable",
            data: ["bundle": [:]],
            retainUntilConsumed: true,
            clearRetainedEvents: ["noNeedUpdate"]
        )
        XCTAssertEqual(testPlugin.retainedUpdaterEventPayloadTypesForTesting(), ["appReady", "updateAvailable"])
    }

    func testBackgroundDownloadTakeoverAfterTimeoutClearsRetainedNoNeedUpdate() {
        let (testPlugin, _) = makeAtBackgroundPlugin()
        testPlugin.seedRetainedUpdaterEventsForTesting([
            ["type": "noNeedUpdate", "data": ["bundle": [:]]],
            ["type": "appReady", "data": ["status": "ok"]]
        ])
        testPlugin.simulateTimedOutDownloadInProgressForTesting()
        testPlugin.backgroundDownload()
        XCTAssertEqual(testPlugin.retainedUpdaterEventPayloadTypesForTesting(), ["appReady"])
    }

    func testTriggerBackgroundUpdateCheckTakeoverAfterTimeoutClearsRetainedNoNeedUpdate() {
        let (testPlugin, _) = makeAtBackgroundPlugin()
        testPlugin.seedRetainedUpdaterEventsForTesting([
            ["type": "noNeedUpdate", "data": ["bundle": [:]]],
            ["type": "appReady", "data": ["status": "ok"]]
        ])
        testPlugin.simulateTimedOutDownloadInProgressForTesting()
        XCTAssertEqual(testPlugin.triggerBackgroundUpdateCheck(), "queued")
        XCTAssertEqual(testPlugin.retainedUpdaterEventPayloadTypesForTesting(), ["appReady"])
    }

    func testNoNeedUpdateUpdaterEventRetentionWhenPeriodicChecksAreDisabled() {
        XCTAssertTrue(
            CapacitorUpdaterPlugin.shouldRetainUpdaterEventWhenForwarding(
                "noNeedUpdate",
                retainUntilConsumed: true,
                periodicNoNeedUpdateRetentionBound: false
            )
        )
        XCTAssertFalse(
            CapacitorUpdaterPlugin.shouldRetainUpdaterEventWhenForwarding(
                "noNeedUpdate",
                retainUntilConsumed: true,
                periodicNoNeedUpdateRetentionBound: true
            )
        )
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.setPeriodCheckDelayForTesting(0)
        testPlugin.notifyListenersOnMainForTesting("noNeedUpdate", data: ["bundle": [:]], retainUntilConsumed: true)
        XCTAssertEqual(testPlugin.notifiedEventRetainValues["updaterEvent"], true)
    }

    func testManualNextClearsBothNoNeedUpdateReplaysOnlyOnSuccess() throws {
        let plugin = CapacitorUpdaterPlugin()
        let updater = FreshDownloadCapgoUpdater()
        plugin.implementation = updater
        plugin.retainedEventArguments = NSMutableDictionary()
        plugin.setPeriodCheckDelayForTesting(0)
        plugin.notifyListenersOnMainForTesting("appReady", data: ["status": "ok"], retainUntilConsumed: true)
        plugin.notifyListenersOnMainForTesting("noNeedUpdate", data: ["bundle": [:]], retainUntilConsumed: true)
        let bundle = makeOnlyDownloadBundle(id: "selected", version: "2.1.0")
        updater.downloadedBundleValue = bundle
        for succeeds in [false, true] {
            updater.setNextBundleSucceeds = succeeds
            var resolved: Bool?
            let call = try XCTUnwrap(CAPPluginCall(
                callbackId: "manual-next", methodName: "next", options: ["id": bundle.getId()],
                success: { _, _ in resolved = true }, error: { _ in resolved = false }
            ))
            plugin.next(call)
            XCTAssertEqual(resolved, succeeds)
            XCTAssertEqual(updater.getNextBundle()?.getId(), succeeds ? bundle.getId() : nil)
            XCTAssertEqual(plugin.retainedEventArguments?.object(forKey: "noNeedUpdate") == nil, succeeds)
            XCTAssertEqual(plugin.retainedUpdaterEventPayloadTypesForTesting(), succeeds ? ["appReady"] : ["appReady", "noNeedUpdate"])
        }
    }

    func testManualNextClearsOnlyReplayPredatingDirectInstall() throws {
        for installBeforeClear in [false, true] {
            let plugin = ManualNextInterleavingPlugin()
            let updater = SplashTimeoutCapgoUpdater()
            let selected = makeOnlyDownloadBundle(id: "selected", version: "2.1.0")
            updater.currentBundleValue = updater.builtinBundleValue
            updater.downloadedBundleValue = selected
            plugin.implementation = updater
            plugin.retainedEventArguments = NSMutableDictionary()
            plugin.setPeriodCheckDelayForTesting(0)
            let generation = plugin.captureBackgroundCheckGenerationForTesting()
            plugin.notifyListenersOnMainForTesting(
                "noNeedUpdate", data: ["bundle": updater.currentBundleValue.toJSON()], retainUntilConsumed: true
            )
            XCTAssertNotNil(plugin.retainedEventArguments?["noNeedUpdate"])
            XCTAssertEqual(plugin.retainedUpdaterEventPayloadTypesForTesting(), ["noNeedUpdate"])

            if installBeforeClear {
                plugin.afterSelection = { plugin in
                    XCTAssertEqual(updater.getNextBundle()?.getId(), selected.getId())
                    XCTAssertEqual(plugin.applyDownloadedBundleForDirectUpdateForTesting(
                        selected, admittedBackgroundCheckGeneration: generation
                    ), .applied)
                    XCTAssertNil(updater.getNextBundle())
                    plugin.endBackGroundTaskWithNotifForTesting(
                        msg: "installed", latestVersionName: selected.getVersionName(), current: updater.getCurrentBundle(), error: false
                    )
                }
            }

            var resolved = false
            plugin.next(try XCTUnwrap(makeNextCall(id: selected.getId()) { resolved = true }))
            XCTAssertTrue(resolved)
            if installBeforeClear {
                XCTAssertEqual(updater.getCurrentBundle().getId(), selected.getId())
                let named = plugin.retainedEventArguments?["noNeedUpdate"] as? [[String: Any]]
                XCTAssertEqual((named?.last?["bundle"] as? [String: Any])?["id"] as? String, selected.getId())
                let forwarded = plugin.retainedEventArguments?[CapacitorUpdaterPlugin.updaterEvent] as? [[String: Any]]
                let replay = forwarded?.last { $0["type"] as? String == "noNeedUpdate" }?["data"] as? [String: Any]
                XCTAssertEqual((replay?["bundle"] as? [String: Any])?["id"] as? String, selected.getId())
            } else {
                XCTAssertEqual(updater.getNextBundle()?.getId(), selected.getId())
                XCTAssertNil(plugin.retainedEventArguments?["noNeedUpdate"])
                XCTAssertFalse(plugin.retainedUpdaterEventPayloadTypesForTesting().contains("noNeedUpdate"))
            }
        }
    }

    func testNextRejectsBelowNativeFloorWithoutChangingQueue() {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        let implementation = FreshDownloadCapgoUpdater()
        implementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        implementation.builtinMinimum = true
        implementation.versionBuild = "2.0.0"
        let queued = BundleInfo(id: "queued-id", version: "2.1.0", status: .SUCCESS, downloaded: Date(), checksum: "a")
        let low = BundleInfo(id: "low-id", version: "1.9.9", status: .SUCCESS, downloaded: Date(), checksum: "b")
        implementation.storedBundleInfoOverrides = [
            queued.getId(): queued,
            low.getId(): low
        ]
        XCTAssertTrue(implementation.setNextBundle(next: queued.getId()))
        XCTAssertEqual(implementation.getNextBundle()?.getId(), queued.getId())
        testPlugin.implementation = implementation

        var rejectedCode: String?
        guard let call = CAPPluginCall(
            callbackId: "next-floor",
            options: ["id": low.getId()],
            success: { _, _ in XCTFail("expected reject") },
            error: { rejectedCode = $0?.code }
        ) else {
            XCTFail("could not build next() call")
            return
        }
        testPlugin.next(call)
        XCTAssertEqual(rejectedCode, "VERSION_BELOW_NATIVE")
        XCTAssertEqual(implementation.lastSetNextBundleId, queued.getId())
    }

    func testNoNeedUpdateNamedRetentionWhenPeriodicChecksAreEnabled() {
        XCTAssertFalse(
            CapacitorUpdaterPlugin.shouldRetainNamedEventWhenForwarding(
                "noNeedUpdate",
                retainUntilConsumed: true,
                periodicNoNeedUpdateRetentionBound: true
            )
        )
        XCTAssertTrue(
            CapacitorUpdaterPlugin.shouldRetainNamedEventWhenForwarding(
                "noNeedUpdate",
                retainUntilConsumed: true,
                periodicNoNeedUpdateRetentionBound: false
            )
        )
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.setPeriodCheckDelayForTesting(300)
        testPlugin.notifyListenersOnMainForTesting("noNeedUpdate", data: ["bundle": [:]], retainUntilConsumed: true)
        XCTAssertEqual(testPlugin.notifiedEventRetainValues["noNeedUpdate"], false)
        testPlugin.setPeriodCheckDelayForTesting(0)
        testPlugin.notifyListenersOnMainForTesting("noNeedUpdate", data: ["bundle": [:]], retainUntilConsumed: true)
        XCTAssertEqual(testPlugin.notifiedEventRetainValues["noNeedUpdate"], true)
    }

    func testEndBackGroundTaskWithNotifSkipsNoNeedUpdateOnError() {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        let current = BundleInfo(
            id: "current",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "c"
        )
        testPlugin.endBackGroundTaskWithNotifForTesting(
            msg: "check failed",
            latestVersionName: "1.0.0",
            current: current,
            error: true
        )
        XCTAssertEqual(testPlugin.notifiedEventPayloads["noNeedUpdate"] as? [String: [String: String]], ["bundle": current.toJSON()])
    }

    func testEveryEventIsForwardedToUpdaterEvent() {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.notifyListenersOnMainForTesting("download", data: ["percent": 10], retainUntilConsumed: false)
        testPlugin.notifyListenersOnMainForTesting("appReady", data: ["status": "ok"], retainUntilConsumed: true)
        testPlugin.notifyListenersOnMainForTesting("majorAvailable", data: ["version": "2.0.0"], retainUntilConsumed: false)

        let forwarded = testPlugin.notifiedEvents.filter { $0.name == "updaterEvent" }
        XCTAssertEqual(forwarded.count, 2)
        XCTAssertEqual(forwarded[0].data?["type"] as? String, "download")
        XCTAssertEqual((forwarded[0].data?["data"] as? [String: Any])?["percent"] as? Int, 10)
        XCTAssertFalse(forwarded[0].retain)
        XCTAssertEqual(forwarded[1].data?["type"] as? String, "appReady")
        XCTAssertEqual((forwarded[1].data?["data"] as? [String: Any])?["status"] as? String, "ok")
        XCTAssertTrue(forwarded[1].retain)
    }

    func testUpdaterEventPayloadHelpers() {
        let payload = CapacitorUpdaterPlugin.updaterEventPayload(eventName: "appReloaded", data: nil)
        XCTAssertEqual(payload["type"] as? String, "appReloaded")
        XCTAssertTrue((payload["data"] as? [String: Any])?.isEmpty ?? false)
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldForwardToUpdaterEvent("updaterEvent"))
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldForwardToUpdaterEvent("majorAvailable"))
        XCTAssertTrue(CapacitorUpdaterPlugin.shouldForwardToUpdaterEvent("breakingAvailable"))
        XCTAssertEqual(CapacitorUpdaterPlugin.updateCheckErrorMetadata(error: "", statusCode: 0), ["error": "unknown"])
    }

    func testNativeStoreUpdateBlockDetection() {
        let underNative = AppVersion()
        underNative.error = "disable_auto_update_under_native"
        XCTAssertTrue(NativeUpdatePromptCoordinator.isNativeStoreUpdateBlock(response: underNative))

        let patch = AppVersion()
        patch.error = "disable_auto_update_to_patch"
        XCTAssertTrue(NativeUpdatePromptCoordinator.isNativeStoreUpdateBlock(response: patch))

        let unrelated = AppVersion()
        unrelated.error = "response_error"
        XCTAssertFalse(NativeUpdatePromptCoordinator.isNativeStoreUpdateBlock(response: unrelated))
    }

    func testNativeUpdatePromptCooldownAndSession() {
        NativeUpdatePromptCoordinator.resetSessionStateForTesting()
        let coordinator = NativeUpdatePromptCoordinator(plugin: nil, cooldownHours: 24)
        UserDefaults.standard.removeObject(forKey: NativeUpdatePromptCoordinator.lastNativeVersionDefaultsKey)
        UserDefaults.standard.removeObject(forKey: NativeUpdatePromptCoordinator.lastShownMsDefaultsKey)

        XCTAssertTrue(coordinator.shouldShowForNativeVersion("100"))
        coordinator.recordShown(nativeVersion: "100")
        XCTAssertFalse(coordinator.shouldShowForNativeVersion("100"))
    }

    func testHasNativeBuildVersionChangedFallsBackToLegacyStoredKey() {
        let nativeBuildKey = "LatestNativeBuildVersion"
        let legacyBuildKey = "LatestVersionNative"
        UserDefaults.standard.removeObject(forKey: nativeBuildKey)
        UserDefaults.standard.set("1", forKey: legacyBuildKey)
        defer {
            UserDefaults.standard.removeObject(forKey: nativeBuildKey)
            UserDefaults.standard.removeObject(forKey: legacyBuildKey)
        }

        plugin.setCurrentBuildVersionForTesting("2")

        XCTAssertTrue(plugin.hasNativeBuildVersionChanged())
    }

    func testReportNativeVersionStatsPersistsFirstSnapshotWithoutEvent() {
        let keys = [
            "CapacitorUpdater.lastVersionOs",
            "CapacitorUpdater.lastVersionBuild",
            "CapacitorUpdater.lastVersionCode"
        ]
        for key in keys {
            UserDefaults.standard.removeObject(forKey: key)
        }
        defer {
            for key in keys {
                UserDefaults.standard.removeObject(forKey: key)
            }
        }

        let statsImplementation = HealthStatsCapgoUpdater()
        plugin.implementation = statsImplementation

        plugin.reportNativeVersionStatsIfChanged(currentVersionBuild: "1.0.0", currentVersionCode: "100", currentVersionOs: "17.0")

        XCTAssertTrue(statsImplementation.sentStatsActions.isEmpty)
        XCTAssertEqual(UserDefaults.standard.string(forKey: "CapacitorUpdater.lastVersionOs"), "17.0")
        XCTAssertEqual(UserDefaults.standard.string(forKey: "CapacitorUpdater.lastVersionBuild"), "1.0.0")
        XCTAssertEqual(UserDefaults.standard.string(forKey: "CapacitorUpdater.lastVersionCode"), "100")
    }

    func testReportNativeVersionStatsSendsChangedOsAndNativeVersionEvents() {
        let values = [
            "CapacitorUpdater.lastVersionOs": "16.0",
            "CapacitorUpdater.lastVersionBuild": "1.0.0",
            "CapacitorUpdater.lastVersionCode": "100"
        ]
        for (key, value) in values {
            UserDefaults.standard.set(value, forKey: key)
        }
        defer {
            for key in values.keys {
                UserDefaults.standard.removeObject(forKey: key)
            }
        }

        let statsImplementation = HealthStatsCapgoUpdater()
        plugin.implementation = statsImplementation

        plugin.reportNativeVersionStatsIfChanged(currentVersionBuild: "1.1.0", currentVersionCode: "101", currentVersionOs: "17.0")

        XCTAssertEqual(statsImplementation.sentStatsActions, ["os_version_changed", "native_app_version_changed"])
        XCTAssertEqual(statsImplementation.sentStatsMetadata[0]?["previous_version_os"], "16.0")
        XCTAssertEqual(statsImplementation.sentStatsMetadata[0]?["current_version_os"], "17.0")
        XCTAssertEqual(statsImplementation.sentStatsMetadata[1]?["previous_version_build"], "1.0.0")
        XCTAssertEqual(statsImplementation.sentStatsMetadata[1]?["current_version_build"], "1.1.0")
        XCTAssertEqual(statsImplementation.sentStatsMetadata[1]?["previous_version_code"], "100")
        XCTAssertEqual(statsImplementation.sentStatsMetadata[1]?["current_version_code"], "101")
        XCTAssertEqual(UserDefaults.standard.string(forKey: "CapacitorUpdater.lastVersionOs"), "17.0")
        XCTAssertEqual(UserDefaults.standard.string(forKey: "CapacitorUpdater.lastVersionBuild"), "1.1.0")
        XCTAssertEqual(UserDefaults.standard.string(forKey: "CapacitorUpdater.lastVersionCode"), "101")
    }

    func testReportNativeVersionStatsKeepsChangedSnapshotPendingUntilStatsAck() {
        let values = [
            "CapacitorUpdater.lastVersionOs": "16.0",
            "CapacitorUpdater.lastVersionBuild": "1.0.0",
            "CapacitorUpdater.lastVersionCode": "100"
        ]
        for (key, value) in values {
            UserDefaults.standard.set(value, forKey: key)
        }
        defer {
            for key in values.keys {
                UserDefaults.standard.removeObject(forKey: key)
            }
        }

        let statsImplementation = HealthStatsCapgoUpdater()
        statsImplementation.acknowledgeStats = false
        plugin.implementation = statsImplementation

        plugin.reportNativeVersionStatsIfChanged(currentVersionBuild: "1.1.0", currentVersionCode: "101", currentVersionOs: "17.0")

        XCTAssertEqual(statsImplementation.sentStatsActions, ["os_version_changed", "native_app_version_changed"])
        XCTAssertEqual(UserDefaults.standard.string(forKey: "CapacitorUpdater.lastVersionOs"), "16.0")
        XCTAssertEqual(UserDefaults.standard.string(forKey: "CapacitorUpdater.lastVersionBuild"), "1.0.0")
        XCTAssertEqual(UserDefaults.standard.string(forKey: "CapacitorUpdater.lastVersionCode"), "100")
    }

    func testNativeVersionStatsAfterNativeBuildResetUseBuiltinBundle() {
        let values = [
            "LatestNativeBuildVersion": "1",
            "CapacitorUpdater.lastVersionOs": "17.0",
            "CapacitorUpdater.lastVersionBuild": "1.0.0",
            "CapacitorUpdater.lastVersionCode": "1"
        ]
        for (key, value) in values {
            UserDefaults.standard.set(value, forKey: key)
        }
        defer {
            for key in values.keys {
                UserDefaults.standard.removeObject(forKey: key)
            }
        }

        let resetPlugin = TestableCapacitorUpdaterPlugin()
        let statsImplementation = ResettingHealthStatsCapgoUpdater()
        statsImplementation.currentBundleValue = BundleInfo(
            id: "ota-id",
            version: "ota-version",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "ota"
        )
        resetPlugin.implementation = statsImplementation
        resetPlugin.setCurrentBuildVersionForTesting("2")

        XCTAssertTrue(resetPlugin.resetCurrentBundleForNativeBuildChangeIfNeeded())
        resetPlugin.reportNativeVersionStatsIfChanged(currentVersionBuild: "2.0.0", currentVersionCode: "2", currentVersionOs: "17.0")

        XCTAssertEqual(statsImplementation.sentStatsActions, ["native_app_version_changed"])
        XCTAssertEqual(statsImplementation.lastStatsVersionName, "builtin")
    }

    func testResetCurrentBundleForNativeBuildChangeIfNeededResetsSynchronously() {
        let nativeBuildKey = "LatestNativeBuildVersion"
        let resetPlugin = TestableCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        resetPlugin.implementation = resetImplementation
        UserDefaults.standard.set("1", forKey: nativeBuildKey)
        defer {
            UserDefaults.standard.removeObject(forKey: nativeBuildKey)
        }

        resetPlugin.setCurrentBuildVersionForTesting("2")

        XCTAssertTrue(resetPlugin.resetCurrentBundleForNativeBuildChangeIfNeeded())
        XCTAssertTrue(resetImplementation.resetCalled)
        XCTAssertTrue(resetImplementation.resetIsInternal)
    }

    private static let appLaunchSessionDefaultsKeys = [
        "CapacitorUpdater.appSessionId",
        "CapacitorUpdater.appSessionForeground",
        "CapacitorUpdater.appSessionStartedAt",
        "CapacitorUpdater.lastReportedUncleanSessionId"
    ]

    private func prepareAppLaunchStartOtaFixture(
        storedNativeBuild: String,
        currentBuild: String
    ) -> (TestableCapacitorUpdaterPlugin, ResettingHealthStatsCapgoUpdater) {
        let nativeBuildKey = "LatestNativeBuildVersion"
        UserDefaults.standard.set(storedNativeBuild, forKey: nativeBuildKey)
        Self.appLaunchSessionDefaultsKeys.forEach { UserDefaults.standard.removeObject(forKey: $0) }

        let resetPlugin = TestableCapacitorUpdaterPlugin()
        let statsImplementation = ResettingHealthStatsCapgoUpdater()
        statsImplementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        statsImplementation.statsUrl = "https://example.com/stats"
        statsImplementation.currentBundleValue = BundleInfo(
            id: "ota-id",
            version: "2.8.35",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "ota"
        )
        resetPlugin.implementation = statsImplementation
        resetPlugin.setCurrentBuildVersionForTesting(currentBuild)
        return (resetPlugin, statsImplementation)
    }

    private func tearDownAppLaunchStartOtaFixture() {
        UserDefaults.standard.removeObject(forKey: "LatestNativeBuildVersion")
        Self.appLaunchSessionDefaultsKeys.forEach { UserDefaults.standard.removeObject(forKey: $0) }
    }

    func testAppLaunchStartReportsBuiltinAfterNativeBuildReset() {
        let (resetPlugin, statsImplementation) = prepareAppLaunchStartOtaFixture(
            storedNativeBuild: "9",
            currentBuild: "15"
        )
        defer { tearDownAppLaunchStartOtaFixture() }
        XCTAssertEqual(statsImplementation.getCurrentBundle().getVersionName(), "2.8.35")

        XCTAssertTrue(
            resetPlugin.resetStartupBundleAndReportAppLaunchStartForTesting(
                resetWhenUpdate: true,
                nativeBuildVersionChanged: true
            )
        )

        XCTAssertEqual(statsImplementation.autoResetCallCount, 1)
        XCTAssertEqual(statsImplementation.resetCallCount, 1)
        XCTAssertEqual(statsImplementation.sentStatsActions, ["app_launch_start"])
        XCTAssertEqual(statsImplementation.lastStatsVersionName, "builtin")
        XCTAssertEqual(statsImplementation.lastStatsMetadata?["source"], "plugin_load")
        XCTAssertNotNil(statsImplementation.lastStatsMetadata?["launch_started_at"])
    }

    func testAppLaunchStartReportsOtaBundleWithoutNativeBuildChange() {
        let (resetPlugin, statsImplementation) = prepareAppLaunchStartOtaFixture(
            storedNativeBuild: "15",
            currentBuild: "15"
        )
        defer { tearDownAppLaunchStartOtaFixture() }

        XCTAssertFalse(
            resetPlugin.resetStartupBundleAndReportAppLaunchStartForTesting(
                resetWhenUpdate: true,
                nativeBuildVersionChanged: false
            )
        )

        // Same fixture, no native-build change: the OTA version is reported, so the builtin
        // result above comes from the native-build reset itself.
        XCTAssertEqual(statsImplementation.resetCallCount, 0)
        XCTAssertEqual(statsImplementation.sentStatsActions, ["app_launch_start"])
        XCTAssertEqual(statsImplementation.lastStatsVersionName, "2.8.35")
    }

    func testLaunchSplashSchedulesAutoSplashscreenTimeoutWhenDirectUpdateIsActive() {
        plugin.configureAutoSplashscreenForTesting(enabled: true, timeoutMs: 5000)
        plugin.configureDirectUpdateModeForTesting("onLaunch", onLaunchDirectUpdateUsed: false)

        plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting()

        XCTAssertTrue(plugin.hasSplashscreenTimeoutScheduledForTesting())
    }

    private func makeSplashTimeoutPlugin(mode: String = "onLaunch") throws -> (SplashTimeoutCapacitorUpdaterPlugin, SplashTimeoutCapgoUpdater) {
        clearDelayStorage()
        CryptoCipher.setLogger(Logger(withTag: "TestLogger"))
        let implementation = SplashTimeoutCapgoUpdater()
        implementation.currentBundleValue = makeOnlyDownloadBundle(id: "current-id", version: "1.0.0", status: .SUCCESS)
        implementation.latestResponse = makeOnlyDownloadLatest()
        implementation.downloadedBundleValue = makeOnlyDownloadBundle()
        let testPlugin = SplashTimeoutCapacitorUpdaterPlugin()
        testPlugin.implementation = implementation
        testPlugin.configureDirectUpdateModeForTesting(mode)
        testPlugin.configureAutoSplashscreenForTesting(enabled: true, timeoutMs: 5000)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        testPlugin.setDelayUpdateUtilsForTesting(try makeDelayUpdateUtils())
        testPlugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting()
        return (testPlugin, implementation)
    }

    private func resumeAfterSplashTimeout(_ testPlugin: SplashTimeoutCapacitorUpdaterPlugin) {
        XCTAssertTrue(testPlugin.hasSplashscreenTimeoutScheduledForTesting())
        testPlugin.fireSplashscreenTimeoutForTesting()
        XCTAssertFalse(testPlugin.shouldUseDirectUpdateForTesting())
        testPlugin.appMovedToBackground()
        testPlugin.appMovedToForeground()
    }

    private func assertDeferredBundleInstallsOnNextBackground(
        plugin testPlugin: SplashTimeoutCapacitorUpdaterPlugin,
        implementation: SplashTimeoutCapgoUpdater,
        expectedBundleId: String,
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        XCTAssertEqual(implementation.getNextBundle()?.getId(), expectedBundleId, file: file, line: line)
        let previousReloadCalls = testPlugin.reloadCalls

        testPlugin.appMovedToBackground()

        XCTAssertEqual(testPlugin.reloadCalls, previousReloadCalls + 1, file: file, line: line)
        XCTAssertEqual(implementation.getCurrentBundle().getId(), expectedBundleId, file: file, line: line)
        XCTAssertNil(implementation.getNextBundle(), file: file, line: line)
        XCTAssertNil(implementation.lastSetNextBundleId, file: file, line: line)
    }

    func testExpiredLaunchDownloadStaysDeferredAfterBackgroundAndForeground() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        defer { implementation.onDownloadStart = nil; clearDelayStorage() }
        implementation.onDownloadStart = {
            XCTAssertTrue(testPlugin.hasConsumedOnLaunchDirectUpdateForTesting)
            self.resumeAfterSplashTimeout(testPlugin)
            XCTAssertFalse(testPlugin.hasSplashscreenTimeoutScheduledForTesting())
        }

        testPlugin.backgroundDownload()

        XCTAssertEqual(implementation.downloadCalls, 1)
        XCTAssertEqual(implementation.stagePendingReloadCalls, 0)
        XCTAssertEqual(testPlugin.reloadCalls, 0)
        XCTAssertEqual(implementation.currentBundleValue.getVersionName(), "1.0.0")
        XCTAssertEqual(implementation.lastSetNextBundleId, "downloaded-id")
        assertDeferredBundleInstallsOnNextBackground(plugin: testPlugin, implementation: implementation, expectedBundleId: "downloaded-id")
    }

    func testExpiredLaunchCachedBundleStaysDeferredAfterBackgroundAndForeground() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        implementation.existingBundleValue = makeOnlyDownloadBundle()
        defer { implementation.onGetLatest = nil; clearDelayStorage() }
        implementation.onGetLatest = { self.resumeAfterSplashTimeout(testPlugin) }

        testPlugin.backgroundDownload()

        XCTAssertEqual(implementation.downloadCalls, 0)
        XCTAssertEqual(implementation.stagePendingReloadCalls, 0)
        XCTAssertEqual(testPlugin.reloadCalls, 0)
        XCTAssertEqual(implementation.lastSetNextBundleId, "downloaded-id")
        assertDeferredBundleInstallsOnNextBackground(plugin: testPlugin, implementation: implementation, expectedBundleId: "downloaded-id")
    }

    func testExpiredLaunchBuiltinStaysDeferredAfterBackgroundAndForeground() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        implementation.latestResponse.version = "builtin"
        defer { implementation.onGetLatest = nil; clearDelayStorage() }
        implementation.onGetLatest = { self.resumeAfterSplashTimeout(testPlugin) }

        testPlugin.backgroundDownload()

        XCTAssertEqual(testPlugin.resetCalls, 0)
        XCTAssertEqual(testPlugin.reloadCalls, 0)
        XCTAssertEqual(implementation.lastSetNextBundleId, BundleInfo.ID_BUILTIN)
        assertDeferredBundleInstallsOnNextBackground(plugin: testPlugin, implementation: implementation, expectedBundleId: BundleInfo.ID_BUILTIN)
    }

    func testUnexpiredLaunchDownloadCanInstallAfterBackgroundAndForeground() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        defer { implementation.onDownloadStart = nil; clearDelayStorage() }
        implementation.onDownloadStart = {
            testPlugin.appMovedToBackground()
            testPlugin.appMovedToForeground()
        }

        testPlugin.backgroundDownload()

        XCTAssertEqual(implementation.stagePendingReloadCalls, 1)
        XCTAssertEqual(testPlugin.reloadCalls, 1)
        XCTAssertEqual(implementation.currentBundleValue.getVersionName(), "2.0.0")
        XCTAssertNil(implementation.lastSetNextBundleId)
    }

    private func makeNextCall(id: String, onResolve: @escaping () -> Void) -> CAPPluginCall? {
        CAPPluginCall(
            callbackId: "next-during-direct-reload-\(id)",
            options: ["id": id],
            success: { _, _ in onResolve() },
            error: { _ in }
        )
    }

    func testDirectUpdateRejectsSupersededAdmissionAtInitialGuard() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        defer { clearDelayStorage() }
        let bundle = try XCTUnwrap(implementation.downloadedBundleValue)
        let staleAdmission = testPlugin.captureBackgroundCheckGenerationForTesting()
        testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        XCTAssertEqual(
            testPlugin.applyDownloadedBundleForDirectUpdateForTesting(
                bundle,
                admittedBackgroundCheckGeneration: staleAdmission
            ),
            .supersededBeforeStaging
        )
        XCTAssertEqual(implementation.stagePendingReloadCalls, 0)
    }

    func testDirectUpdateRevalidatesBackgroundCheckUnderDownloadAndNextLocks() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        defer {
            testPlugin.directUpdateBeforeDownloadLockForTesting = nil
            clearDelayStorage()
        }
        let bundle = try XCTUnwrap(implementation.downloadedBundleValue)
        let admitted = testPlugin.captureBackgroundCheckGenerationForTesting()
        testPlugin.directUpdateBeforeDownloadLockForTesting = {
            testPlugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        }
        XCTAssertEqual(
            testPlugin.applyDownloadedBundleForDirectUpdateForTesting(
                bundle,
                admittedBackgroundCheckGeneration: admitted
            ),
            .supersededBeforeStaging
        )
        XCTAssertEqual(implementation.stagePendingReloadCalls, 0)
    }

    func testDirectUpdateKeepsNextBundleQueuedByJsDuringReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        defer { testPlugin.onReload = nil; clearDelayStorage() }
        var jsNextResolved = false
        testPlugin.onReload = {
            // JS queues another bundle while the direct update's reload is in flight.
            guard let call = self.makeNextCall(id: BundleInfo.ID_BUILTIN, onResolve: { jsNextResolved = true }) else {
                XCTFail("could not build next() call")
                return
            }
            testPlugin.next(call)
        }

        testPlugin.backgroundDownload()

        XCTAssertTrue(jsNextResolved)
        XCTAssertEqual(implementation.stagePendingReloadCalls, 1)
        XCTAssertEqual(testPlugin.reloadCalls, 1)
        // The direct update still completes the activation of 2.0.0 and publishes it...
        XCTAssertEqual(implementation.currentBundleValue.getVersionName(), "2.0.0")
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("set"))
        // ...but keeps the bundle the app queued instead of clearing it.
        XCTAssertEqual(implementation.getNextBundle()?.getId(), BundleInfo.ID_BUILTIN)
    }

    func testDirectUpdateRollsBackBundleMarkedErrorDuringReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        // The rollback restores persisted reset state, which logs through the updater.
        implementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        let savedResetState = implementation.captureResetState()
        defer {
            testPlugin.onReload = nil
            implementation.restoreResetState(savedResetState)
            clearDelayStorage()
        }
        let downloadedId = try XCTUnwrap(implementation.downloadedBundleValue?.getId())
        let downloadedVersion = try XCTUnwrap(implementation.downloadedBundleValue?.getVersionName())
        testPlugin.onReload = {
            // setBundleError fails the bundle while its direct-update reload is in flight.
            implementation.storedBundleInfoOverrides[downloadedId] = BundleInfo(
                id: downloadedId,
                version: downloadedVersion,
                status: .ERROR,
                downloaded: Date(),
                checksum: "abc"
            )
        }

        testPlugin.backgroundDownload()

        XCTAssertEqual(implementation.stagePendingReloadCalls, 1)
        XCTAssertFalse(testPlugin.notifiedEventNames.contains("set"))
        XCTAssertNil(implementation.lastSetNextBundleId)
        XCTAssertNil(implementation.getNextBundle())
    }

    func testDirectUpdateIsSupersededByJsReloadDuringItsReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        implementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        let savedResetState = implementation.captureResetState()
        defer {
            testPlugin.onReload = nil
            implementation.restoreResetState(savedResetState)
            clearDelayStorage()
        }
        let directVersion = try XCTUnwrap(implementation.downloadedBundleValue?.getVersionName())
        var jsReloadStarted = false
        var jsReloadResolved = false
        testPlugin.onReload = {
            guard !jsReloadStarted else {
                return
            }
            jsReloadStarted = true
            // While the direct update reloads, JS queues the builtin bundle and calls reload(), which activates it.
            _ = implementation.setNextBundle(next: BundleInfo.ID_BUILTIN)
            let call = CAPPluginCall(
                callbackId: "reload-during-direct-update",
                options: [:],
                success: { _, _ in jsReloadResolved = true },
                error: { _ in XCTFail("reload() should apply the queued bundle") }
            )
            if let call {
                testPlugin.reload(call)
            }
        }

        testPlugin.backgroundDownload()

        XCTAssertTrue(jsReloadResolved)
        let setBundleVersions = testPlugin.notifiedEvents
            .filter { $0.name == "set" }
            .compactMap { ($0.data?["bundle"] as? [String: Any])?["version"] as? String }
        // Only reload() publishes its activation; the superseded direct update must not emit set(2.0.0) after it.
        XCTAssertFalse(setBundleVersions.contains(directVersion))
        XCTAssertEqual(setBundleVersions.count, 1)
    }

    func testDirectUpdateIsSupersededByBackgroundInstallDuringItsReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        // installNext logs synchronously under nextBundleLock before returning.
        // Simulator log backpressure must not gate the background completion signal.
        testPlugin.logger.level = .silent
        implementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        defer { testPlugin.onReload = nil; clearDelayStorage() }
        let builtin = implementation.builtinBundleValue
        let directVersion = try XCTUnwrap(implementation.downloadedBundleValue?.getVersionName())
        var backgroundInstalled = false
        testPlugin.onReload = {
            guard !backgroundInstalled else {
                return
            }
            backgroundInstalled = true
            // While the direct update reloads, the app goes to background and installs a queued bundle from
            // another thread, as the background-task path does.
            XCTAssertTrue(implementation.setNextBundle(next: BundleInfo.ID_BUILTIN))
            let installDone = DispatchSemaphore(value: 0)
            DispatchQueue.global().async {
                XCTAssertTrue(testPlugin.installNextForTesting())
                installDone.signal()
            }
            XCTAssertEqual(installDone.wait(timeout: .now() + 5), .success)
        }

        testPlugin.backgroundDownload()

        XCTAssertTrue(backgroundInstalled)
        XCTAssertEqual(implementation.currentBundleValue.getId(), builtin.getId())
        let setBundleVersions = testPlugin.notifiedEvents
            .filter { $0.name == "set" }
            .compactMap { ($0.data?["bundle"] as? [String: Any])?["version"] as? String }
        XCTAssertFalse(setBundleVersions.contains(directVersion))
    }

    func testBackgroundInstallIsSupersededByJsReloadDuringItsReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        implementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        let savedResetState = implementation.captureResetState()
        defer {
            testPlugin.onReload = nil
            implementation.restoreResetState(savedResetState)
            clearDelayStorage()
        }
        let downloaded = try XCTUnwrap(implementation.downloadedBundleValue)
        XCTAssertTrue(implementation.setNextBundle(next: downloaded.getId()))
        var jsReloadStarted = false
        var jsReloadResolved = false
        testPlugin.onReload = {
            guard !jsReloadStarted else {
                return
            }
            jsReloadStarted = true
            // While the background install reloads, JS queues the builtin bundle and calls reload(), which activates it.
            _ = implementation.setNextBundle(next: BundleInfo.ID_BUILTIN)
            let call = CAPPluginCall(
                callbackId: "reload-during-background-install",
                options: [:],
                success: { _, _ in jsReloadResolved = true },
                error: { _ in XCTFail("reload() should apply the queued bundle") }
            )
            if let call {
                testPlugin.reload(call)
            }
        }

        XCTAssertFalse(testPlugin.installNextForTesting())

        XCTAssertTrue(jsReloadResolved)
        XCTAssertTrue(implementation.getCurrentBundle().isBuiltin())
        let setBundleVersions = testPlugin.notifiedEvents
            .filter { $0.name == "set" }
            .compactMap { ($0.data?["bundle"] as? [String: Any])?["version"] as? String }
        // Only reload() publishes its activation; the superseded install must not emit a stale set event after it.
        XCTAssertFalse(setBundleVersions.contains(downloaded.getVersionName()))
        XCTAssertEqual(setBundleVersions.count, 1)
    }

    func testJsReloadIsSupersededByBackgroundInstallDuringItsReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        implementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        let savedResetState = implementation.captureResetState()
        defer {
            testPlugin.onReload = nil
            implementation.restoreResetState(savedResetState)
            clearDelayStorage()
        }
        let downloaded = try XCTUnwrap(implementation.downloadedBundleValue)
        XCTAssertTrue(implementation.setNextBundle(next: downloaded.getId()))
        var backgroundInstalled = false
        testPlugin.onReload = {
            guard !backgroundInstalled else {
                return
            }
            backgroundInstalled = true
            // While reload() applies the queued bundle, the app goes to background and installs another queued bundle.
            _ = implementation.setNextBundle(next: BundleInfo.ID_BUILTIN)
            XCTAssertTrue(testPlugin.installNextForTesting())
        }
        var jsReloadResolved = false
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "reload-superseded-by-background-install",
            options: [:],
            success: { _, _ in jsReloadResolved = true },
            error: { _ in XCTFail("reload() should resolve once its reload succeeded") }
        ))

        testPlugin.reload(call)

        XCTAssertTrue(backgroundInstalled)
        XCTAssertTrue(jsReloadResolved)
        XCTAssertTrue(implementation.currentBundleValue.isBuiltin())
        let setBundleVersions = testPlugin.notifiedEvents
            .filter { $0.name == "set" }
            .compactMap { ($0.data?["bundle"] as? [String: Any])?["version"] as? String }
        // Only the background install publishes its activation; the superseded reload must not emit set(2.0.0) after it.
        XCTAssertFalse(setBundleVersions.contains(downloaded.getVersionName()))
        XCTAssertEqual(setBundleVersions.count, 1)
    }

    func testFailedBackgroundInstallKeepsNextBundleQueuedByJsDuringReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        implementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        let savedResetState = implementation.captureResetState()
        defer {
            testPlugin.onReload = nil
            testPlugin.reloadResult = nil
            implementation.restoreResetState(savedResetState)
            clearDelayStorage()
        }
        let downloaded = try XCTUnwrap(implementation.downloadedBundleValue)
        let previousActiveId = implementation.currentBundleValue.getId()
        XCTAssertNotEqual(previousActiveId, downloaded.getId())
        XCTAssertTrue(implementation.setNextBundle(next: downloaded.getId()))
        var jsNextResolved = false
        testPlugin.reloadResult = { _ in false }
        testPlugin.onReload = {
            // JS queues another bundle while the background install's reload is in flight; then the reload fails.
            guard let call = self.makeNextCall(id: BundleInfo.ID_BUILTIN, onResolve: { jsNextResolved = true }) else {
                XCTFail("could not build next() call")
                return
            }
            testPlugin.next(call)
        }

        XCTAssertFalse(testPlugin.installNextForTesting())

        XCTAssertTrue(jsNextResolved)
        // The rollback must not overwrite the app's newer queue with the pre-install snapshot.
        XCTAssertEqual(implementation.captureResetState().nextBundleId, BundleInfo.ID_BUILTIN)
        XCTAssertFalse(testPlugin.notifiedEventNames.contains("set"))
        // The failed activation is rolled back to the previously active bundle.
        XCTAssertEqual(implementation.getCurrentBundle().getId(), previousActiveId)
    }

    func testFailedDirectBuiltinResetKeepsQueueWrittenDuringReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin(mode: "always")
        implementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        implementation.latestResponse.version = "builtin"
        let savedResetState = implementation.captureResetState()
        defer {
            testPlugin.onReload = nil
            testPlugin.reloadResult = nil
            implementation.restoreResetState(savedResetState)
            clearDelayStorage()
        }
        let previousActiveId = implementation.currentBundleValue.getId()
        let queuedId = try XCTUnwrap(implementation.downloadedBundleValue?.getId())
        testPlugin.reloadResult = { _ in false }
        testPlugin.onReload = {
            guard let call = self.makeNextCall(id: queuedId, onResolve: {}) else {
                XCTFail("could not build next() call")
                return
            }
            testPlugin.next(call)
        }

        testPlugin.backgroundDownload()

        XCTAssertEqual(implementation.captureResetState().nextBundleId, queuedId)
        XCTAssertEqual(implementation.getCurrentBundle().getId(), previousActiveId)
    }

    func testFailedBackgroundInstallKeepsBuiltinQueuedByUpdateCheckDuringReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        implementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        let savedResetState = implementation.captureResetState()
        defer {
            testPlugin.onReload = nil
            testPlugin.reloadResult = nil
            implementation.restoreResetState(savedResetState)
            clearDelayStorage()
        }
        let downloaded = try XCTUnwrap(implementation.downloadedBundleValue)
        let previousActiveId = implementation.currentBundleValue.getId()
        XCTAssertNotEqual(previousActiveId, downloaded.getId())
        XCTAssertTrue(implementation.setNextBundle(next: downloaded.getId()))
        testPlugin.reloadResult = { _ in false }
        testPlugin.onReload = {
            // An update check whose latest version is builtin queues it while the background install reloads.
            XCTAssertTrue(testPlugin.queueBuiltinBundleAsNextForTesting())
        }

        XCTAssertFalse(testPlugin.installNextForTesting())

        XCTAssertEqual(implementation.captureResetState().nextBundleId, BundleInfo.ID_BUILTIN)
        // The failed activation is rolled back to the previously active bundle.
        XCTAssertEqual(implementation.getCurrentBundle().getId(), previousActiveId)
    }

    func testFailedJsReloadKeepsNextBundleQueuedByJsDuringReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        implementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        let savedResetState = implementation.captureResetState()
        defer {
            testPlugin.onReload = nil
            testPlugin.reloadResult = nil
            implementation.restoreResetState(savedResetState)
            clearDelayStorage()
        }
        let downloaded = try XCTUnwrap(implementation.downloadedBundleValue)
        let previousActiveId = implementation.currentBundleValue.getId()
        XCTAssertNotEqual(previousActiveId, downloaded.getId())
        XCTAssertTrue(implementation.setNextBundle(next: downloaded.getId()))
        var jsNextResolved = false
        testPlugin.reloadResult = { _ in false }
        testPlugin.onReload = {
            guard let call = self.makeNextCall(id: BundleInfo.ID_BUILTIN, onResolve: { jsNextResolved = true }) else {
                XCTFail("could not build next() call")
                return
            }
            testPlugin.next(call)
        }
        var reloadRejected = false
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "failed-reload-with-next",
            options: [:],
            success: { _, _ in XCTFail("reload() should reject when its reload fails") },
            error: { _ in reloadRejected = true }
        ))

        testPlugin.reload(call)

        XCTAssertTrue(jsNextResolved)
        XCTAssertTrue(reloadRejected)
        XCTAssertEqual(implementation.captureResetState().nextBundleId, BundleInfo.ID_BUILTIN)
        // The failed activation is rolled back to the previously active bundle.
        XCTAssertEqual(implementation.getCurrentBundle().getId(), previousActiveId)
    }

    func testFailedBackgroundInstallDoesNotRevertConcurrentJsReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        implementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        let savedResetState = implementation.captureResetState()
        defer {
            testPlugin.onReload = nil
            testPlugin.reloadResult = nil
            implementation.restoreResetState(savedResetState)
            clearDelayStorage()
        }
        let downloaded = try XCTUnwrap(implementation.downloadedBundleValue)
        XCTAssertTrue(implementation.setNextBundle(next: downloaded.getId()))
        // The background install's own reload (call 1) fails; the nested JS reload (call 2) succeeds.
        testPlugin.reloadResult = { call in call != 1 }
        var stateAfterJsReload: CapgoUpdater.ResetState?
        testPlugin.onReload = {
            guard stateAfterJsReload == nil, testPlugin.reloadCalls == 1 else {
                return
            }
            // JS queues the builtin bundle and reloads into it while the background install reloads.
            _ = implementation.setNextBundle(next: BundleInfo.ID_BUILTIN)
            if let call = CAPPluginCall(
                callbackId: "reload-during-failed-background-install",
                options: [:],
                success: { _, _ in },
                error: { _ in XCTFail("reload() should apply the queued bundle") }
            ) {
                testPlugin.reload(call)
            }
            stateAfterJsReload = implementation.captureResetState()
        }

        XCTAssertFalse(testPlugin.installNextForTesting())

        let expected = try XCTUnwrap(stateAfterJsReload)
        let actual = implementation.captureResetState()
        // The failed install must not roll back over the activation JS completed during its reload.
        XCTAssertEqual(actual.currentBundlePath, expected.currentBundlePath)
        XCTAssertEqual(actual.fallbackBundleId, expected.fallbackBundleId)
        XCTAssertEqual(actual.nextBundleId, expected.nextBundleId)
        // The bundle JS activated stays active.
        XCTAssertTrue(implementation.getCurrentBundle().isBuiltin())
    }

    func testCompletedDownloadFingerprintsArePrunedForBundlesWithoutStoredRecord() {
        // Ids with no stored record behave like bundles removed by autoDeletePrevious; getBundleInfo(id:)
        // returns a PENDING placeholder for them, which previously kept their fingerprints forever.
        plugin.implementation.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        let staleIds = (0..<40).map { "pruned-fingerprint-\($0)-\(UUID().uuidString)" }
        for id in staleIds {
            plugin.recordCompletedZipDownloadForTesting(bundleId: id)
        }

        // Pruning runs once the map exceeds 16 entries and always keeps the id just recorded.
        let remaining = plugin.completedDownloadFingerprintIdsForTesting
        XCTAssertLessThanOrEqual(remaining.count, 17)
        XCTAssertTrue(remaining.contains(staleIds[staleIds.count - 1]))
    }

    func testDirectUpdateIgnoresRejectedNextDuringReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
        defer { testPlugin.onReload = nil; clearDelayStorage() }
        var rejectedNextResolved = false
        testPlugin.onReload = {
            // A next() for a bundle that is not installed changes nothing and must not invalidate the update.
            guard let call = self.makeNextCall(id: "not-installed", onResolve: { rejectedNextResolved = true }) else {
                XCTFail("could not build next() call")
                return
            }
            testPlugin.next(call)
        }

        testPlugin.backgroundDownload()

        XCTAssertFalse(rejectedNextResolved)
        XCTAssertEqual(implementation.currentBundleValue.getVersionName(), "2.0.0")
        XCTAssertTrue(testPlugin.notifiedEventNames.contains("set"))
        XCTAssertNil(implementation.getNextBundle())
    }

    func testLaterAlwaysDownloadCanInstallAfterEarlierSplashTimeout() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin(mode: "always")
        defer { implementation.onDownloadStart = nil; clearDelayStorage() }
        implementation.onDownloadStart = { self.resumeAfterSplashTimeout(testPlugin) }
        testPlugin.backgroundDownload()
        XCTAssertEqual(testPlugin.reloadCalls, 0)

        implementation.onDownloadStart = nil
        testPlugin.backgroundDownload()

        XCTAssertEqual(implementation.stagePendingReloadCalls, 1)
        XCTAssertEqual(testPlugin.reloadCalls, 1)
        XCTAssertEqual(implementation.currentBundleValue.getVersionName(), "2.0.0")
    }

    func testLaunchSplashDoesNotScheduleTimeoutAfterOnLaunchDirectUpdateConsumed() {
        plugin.configureAutoSplashscreenForTesting(enabled: true, timeoutMs: 5000)
        plugin.configureDirectUpdateModeForTesting("onLaunch", onLaunchDirectUpdateUsed: true)

        plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting()

        XCTAssertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting())
    }

    func testLaunchSplashTimeoutDoesNotConsumeAtInstallDirectUpdateWindow() {
        plugin.configureAutoSplashscreenForTesting(enabled: true, timeoutMs: 5000)
        plugin.configureDirectUpdateModeForTesting("atInstall", onLaunchDirectUpdateUsed: false)
        plugin.setWasRecentlyInstalledOrUpdatedForTesting(true)

        plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting()

        XCTAssertTrue(plugin.hasSplashscreenTimeoutScheduledForTesting())
        XCTAssertTrue(plugin.shouldUseDirectUpdateForTesting())
    }

    func testShowSplashscreenOptionsDisableAutoHide() {
        let options = plugin.splashscreenOptionsForTesting(methodName: "show")

        XCTAssertEqual(options["autoHide"] as? Bool, false)
        XCTAssertEqual(options["fadeInDuration"] as? Int, 0)
    }

    func testHideSplashscreenOptionsStayEmpty() {
        let options = plugin.splashscreenOptionsForTesting(methodName: "hide")

        XCTAssertTrue(options.isEmpty)
    }

    func testSplashscreenInvocationTokenRejectsStaleRequests() {
        XCTAssertTrue(plugin.isCurrentSplashscreenInvocationTokenForTesting(0))

        plugin.advanceSplashscreenInvocationTokenForTesting()

        XCTAssertFalse(plugin.isCurrentSplashscreenInvocationTokenForTesting(0))
    }

    func testDelayUpdateUtilsSetMultiDelayStoresMultipleConditions() throws {
        let utils = try makeDelayUpdateUtils()
        clearDelayStorage()
        defer { clearDelayStorage() }
        let json = try makeDelayConditionsJSON()

        XCTAssertTrue(utils.setMultiDelay(delayConditions: json))
        XCTAssertEqual(UserDefaults.standard.string(forKey: delayPreferencesKey), json)
    }

    func testDelayUpdateUtilsCheckCancelDelayKilledKeepsOtherConditions() throws {
        let utils = try makeDelayUpdateUtils()
        clearDelayStorage()
        defer { clearDelayStorage() }
        let json = try makeDelayConditionsJSON()
        XCTAssertTrue(utils.setMultiDelay(delayConditions: json))

        utils.checkCancelDelay(source: .killed)

        let stored = try XCTUnwrap(UserDefaults.standard.string(forKey: delayPreferencesKey))
        let storedData = try XCTUnwrap(stored.data(using: .utf8))
        let parsed = try XCTUnwrap(JSONSerialization.jsonObject(with: storedData) as? [[String: String]])

        XCTAssertEqual(parsed.count, 1)
        XCTAssertEqual(parsed.first?["kind"], "background")
        XCTAssertEqual(parsed.first?["value"], "5000")
    }

    func testDelayUpdateUtilsCheckCancelDelayOrModeKilledCancelsImmediately() throws {
        let utils = try makeDelayUpdateUtils()
        clearDelayStorage()
        defer { clearDelayStorage() }
        let json = try makeDelayConditionsJSON()
        XCTAssertTrue(utils.setMultiDelay(delayConditions: json))
        XCTAssertTrue(utils.setConditionMode(DelayUpdateUtils.DELAY_CONDITION_MODE_OR))

        utils.checkCancelDelay(source: .killed)

        XCTAssertNil(UserDefaults.standard.string(forKey: delayPreferencesKey))
        XCTAssertNil(UserDefaults.standard.string(forKey: delayConditionModeKey))
    }

    func testDelayUpdateUtilsSetConditionModePersistsValue() throws {
        let utils = try makeDelayUpdateUtils()
        clearDelayStorage()
        defer { clearDelayStorage() }

        XCTAssertTrue(utils.setConditionMode(DelayUpdateUtils.DELAY_CONDITION_MODE_OR))
        XCTAssertEqual(utils.getConditionMode(), DelayUpdateUtils.DELAY_CONDITION_MODE_OR)
    }

    // MARK: - DelayUntilNext Tests

    func testDelayUntilNextDescription() {
        XCTAssertEqual(DelayUntilNext.background.description, "background")
        XCTAssertEqual(DelayUntilNext.kill.description, "kill")
        XCTAssertEqual(DelayUntilNext.nativeVersion.description, "nativeVersion")
        XCTAssertEqual(DelayUntilNext.date.description, "date")
    }

    func testDelayUntilNextEncodeDecode() throws {
        let original = DelayUntilNext.background

        // Encode
        let encoder = JSONEncoder()
        let data = try encoder.encode(original)

        // Decode
        let decoder = JSONDecoder()
        let decoded = try decoder.decode(DelayUntilNext.self, from: data)

        XCTAssertEqual(decoded, original)
    }

    // MARK: - Logger Tests

    func testLoggerInitialization() {
        let logger = Logger(withTag: "TestTag")
        XCTAssertNotNil(logger)

        // Test different log levels
        logger.debug("Debug message")
        logger.info("Info message")
        logger.error("Error message")
        // No assertions here as logger just prints, but we ensure no crashes
    }

    // MARK: - UserDefaults Extension Tests

    func testSetAndGetObject() {
        let testObject = ["key": "value", "number": 42] as [String: Any]
        UserDefaults.standard.set(testObject, forKey: "test_object")

        let retrievedObject = UserDefaults.standard.object(forKey: "test_object") as? [String: Any]
        XCTAssertNotNil(retrievedObject)
        XCTAssertEqual(retrievedObject?["key"] as? String, "value")
        XCTAssertEqual(retrievedObject?["number"] as? Int, 42)

        // Clean up
        UserDefaults.standard.removeObject(forKey: "test_object")
    }

    func testSetAndGetDictionary() {
        let testDict = ["id": "1", "name": "Test"]
        UserDefaults.standard.set(testDict, forKey: "test_dict")

        let retrievedDict = UserDefaults.standard.dictionary(forKey: "test_dict")
        XCTAssertNotNil(retrievedDict)
        XCTAssertEqual(retrievedDict?["id"] as? String, "1")
        XCTAssertEqual(retrievedDict?["name"] as? String, "Test")

        // Clean up
        UserDefaults.standard.removeObject(forKey: "test_dict")
    }

    // MARK: - File System Tests

    func testFileOperations() {
        let testPath = NSTemporaryDirectory().appending("test_file.txt")
        let testContent = "Test content"

        // Test file creation
        let success = FileManager.default.createFile(
            atPath: testPath,
            contents: testContent.data(using: .utf8),
            attributes: nil
        )
        XCTAssertTrue(success)

        // Test file existence
        XCTAssertTrue(FileManager.default.fileExists(atPath: testPath))

        // Test file deletion
        do {
            try FileManager.default.removeItem(atPath: testPath)
            XCTAssertFalse(FileManager.default.fileExists(atPath: testPath))
        } catch {
            XCTFail("Failed to delete test file: \(error)")
        }
    }

    // MARK: - Bundle Path Tests

    func testBundlePathGeneration() {
        let bundleId = "test-bundle-123"

        // Generate a mock bundle path
        let documentsPath = NSSearchPathForDirectoriesInDomains(.documentDirectory, .userDomainMask, true).first!
        let bundlePath = documentsPath.appending("/\(bundleId)")

        XCTAssertTrue(bundlePath.contains(bundleId))
        XCTAssertTrue(bundlePath.contains("Documents"))
    }

    // MARK: - Date Extension Tests

    func testDateISO8601Formatting() {
        let date = Date(timeIntervalSince1970: 0)
        let formatted = date.iso8601withFractionalSeconds

        XCTAssertNotNil(formatted)
        XCTAssertTrue(formatted.contains("1970"))
    }

    // MARK: - String Extension Tests

    func testStringTrim() {
        let testString = "  test string  "
        let trimmed = testString.trim()

        XCTAssertEqual(trimmed, "test string")
    }

    func testStringTrimWithNewlines() {
        let testString = "\n\ntest\n\n"
        let trimmed = testString.trim()

        XCTAssertEqual(trimmed, "test")
    }

    // MARK: - CapgoUpdater Tests

    func testCapgoUpdaterInitialization() {
        let updater = CapgoUpdater()
        XCTAssertNotNil(updater)
    }

    func testInfoObjectParametersIncludeInstallSource() {
        let info = InfoObject(
            platform: "ios",
            device_id: "device-id",
            app_id: "com.example.app",
            custom_id: "",
            version_build: "1.0.0",
            version_code: "1",
            version_os: "18.0",
            version_name: "builtin",
            old_version_name: "",
            plugin_version: "8.0.0",
            is_emulator: false,
            is_prod: true,
            installSource: "app_store",
            action: "set",
            channel: nil,
            defaultChannel: "production",
            key_id: nil
        )

        XCTAssertEqual(info.toParameters()["install_source"] as? String, "app_store")
    }

    func testZipEntryPathRejectsSiblingPrefixPathTraversal() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let base = root.appendingPathComponent("bundle")
        try FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        XCTAssertThrowsError(
            try CapgoUpdater.resolvePathInsideDirectory(
                baseDirectory: base,
                relativePath: "../bundle-evil/pwned.txt"
            )
        )
        XCTAssertFalse(FileManager.default.fileExists(atPath: root.appendingPathComponent("bundle-evil/pwned.txt").path))
    }

    func testManifestTargetPathRejectsPathTraversalAfterBrotliSuffixIsRemoved() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let base = root.appendingPathComponent("bundle")
        try FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        XCTAssertThrowsError(
            try CapgoUpdater.resolveManifestTargetPath(
                baseDirectory: base,
                fileName: "../bundle-evil/app.js.br"
            )
        )
        XCTAssertFalse(FileManager.default.fileExists(atPath: root.appendingPathComponent("bundle-evil/app.js").path))
    }

    func testManifestTargetPathAllowsNestedBrotliFileInsideBundle() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let base = root.appendingPathComponent("bundle")
        try FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        let resolved = try CapgoUpdater.resolveManifestTargetPath(
            baseDirectory: base,
            fileName: "assets/app.js.br"
        )

        XCTAssertEqual(
            resolved.standardizedFileURL.path,
            base.appendingPathComponent("assets/app.js").standardizedFileURL.path
        )
    }

    func testResolvePathInsideDirectoryRejectsAbsolutePaths() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let base = root.appendingPathComponent("bundle")
        try FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        XCTAssertThrowsError(
            try CapgoUpdater.resolvePathInsideDirectory(baseDirectory: base, relativePath: "/etc/passwd")
        ) { error in
            XCTAssertEqual(error as? CapgoUpdater.SecurePathError, .absolutePath)
        }
    }

    func testResolvePathInsideDirectoryRejectsBackslashes() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let base = root.appendingPathComponent("bundle")
        try FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        XCTAssertThrowsError(
            try CapgoUpdater.resolvePathInsideDirectory(baseDirectory: base, relativePath: "assets\\app.js")
        ) { error in
            XCTAssertEqual(error as? CapgoUpdater.SecurePathError, .windowsPath)
        }
    }

    func testResolvePathInsideDirectoryRejectsNullBytes() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let base = root.appendingPathComponent("bundle")
        try FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        XCTAssertThrowsError(
            try CapgoUpdater.resolvePathInsideDirectory(baseDirectory: base, relativePath: "assets\0app.js")
        ) { error in
            XCTAssertEqual(error as? CapgoUpdater.SecurePathError, .windowsPath)
        }
    }

    func testResolvePathInsideDirectoryRejectsDotDotSegments() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let base = root.appendingPathComponent("bundle")
        try FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        XCTAssertThrowsError(
            try CapgoUpdater.resolvePathInsideDirectory(baseDirectory: base, relativePath: "assets/../../secret.js")
        ) { error in
            XCTAssertEqual(error as? CapgoUpdater.SecurePathError, .pathTraversal)
        }
        XCTAssertThrowsError(
            try CapgoUpdater.resolvePathInsideDirectory(baseDirectory: base, relativePath: "../secret.js")
        ) { error in
            XCTAssertEqual(error as? CapgoUpdater.SecurePathError, .pathTraversal)
        }
    }

    func testResolvePathInsideDirectoryRejectsDotAsBaseDirectory() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let base = root.appendingPathComponent("bundle")
        try FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        XCTAssertThrowsError(
            try CapgoUpdater.resolvePathInsideDirectory(baseDirectory: base, relativePath: ".")
        ) { error in
            XCTAssertEqual(error as? CapgoUpdater.SecurePathError, .pathTraversal)
        }
    }

    func testRememberManifestTargetRejectsDuplicateCanonicalPaths() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let base = root.appendingPathComponent("bundle")
        try FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        let plain = try CapgoUpdater.resolveManifestTargetPath(baseDirectory: base, fileName: "assets/app.js")
        let brotli = try CapgoUpdater.resolveManifestTargetPath(baseDirectory: base, fileName: "assets/app.js.br")
        var seen = Set<String>()

        XCTAssertTrue(CapgoUpdater.rememberManifestTarget(&seen, targetFile: plain))
        XCTAssertFalse(CapgoUpdater.rememberManifestTarget(&seen, targetFile: brotli))
    }

    func testResolveBundleDirectoryRejectsAbsolutePath() throws {
        let libraryDir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: libraryDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: libraryDir) }

        XCTAssertThrowsError(
            try CapgoUpdater.resolveBundleDirectory(libraryDir: libraryDir, bundleId: "/tmp/evil")
        )
    }

    func testResolveBundleDirectoryRejectsPathTraversal() throws {
        let libraryDir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: libraryDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: libraryDir) }

        XCTAssertThrowsError(
            try CapgoUpdater.resolveBundleDirectory(libraryDir: libraryDir, bundleId: "../outside-target")
        )
    }

    func testDeleteRejectsPathTraversalOutsideBundleRoot() throws {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))

        let deleted = updater.delete(id: "../outside-target", removeInfo: true)

        XCTAssertFalse(deleted)
    }

    func testDeleteRemovesLegitimateInSandboxBundle() throws {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))
        let bundleId = "sandbox-\(UUID().uuidString)"
        let bundleDir = try updater.getBundleDirectory(id: bundleId)
        try FileManager.default.createDirectory(at: bundleDir, withIntermediateDirectories: true)
        try "<html></html>".write(to: bundleDir.appendingPathComponent("index.html"), atomically: true, encoding: .utf8)
        defer { try? FileManager.default.removeItem(at: bundleDir) }

        let deleted = updater.delete(id: bundleId, removeInfo: true)

        XCTAssertTrue(deleted)
        XCTAssertFalse(FileManager.default.fileExists(atPath: bundleDir.path))
    }

    func testResolveBundleDirectoryRejectsDotAsBundleRoot() throws {
        let libraryDir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: libraryDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: libraryDir) }

        XCTAssertThrowsError(
            try CapgoUpdater.resolveBundleDirectory(libraryDir: libraryDir, bundleId: ".")
        )
    }

    func testDeleteRejectsDotBundleId() throws {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger"))

        XCTAssertFalse(updater.delete(id: ".", removeInfo: true))
    }

    // MARK: - Performance Tests

    func testPerformanceStringTrim() {
        let testString = "  test string with spaces  "

        self.measure {
            for _ in 0..<10000 {
                _ = testString.trim()
            }
        }
    }

    func testPerformanceDateFormatting() {
        let date = Date()

        self.measure {
            for _ in 0..<1000 {
                _ = date.iso8601withFractionalSeconds
            }
        }
    }

    func testPerformanceBundleInfoEncoding() {
        let bundleInfo = BundleInfo(
            id: "test-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )

        self.measure {
            for _ in 0..<1000 {
                if let data = try? JSONEncoder().encode(bundleInfo) {
                    _ = try? JSONDecoder().decode(BundleInfo.self, from: data)
                }
            }
        }
    }

    func testPerformanceDelayConditionOperations() {
        let condition = DelayCondition(kind: .background, value: "test")

        self.measure {
            for _ in 0..<1000 {
                _ = condition.toJSON()
                _ = condition.toString()
                _ = condition.getKind()
            }
        }
    }

    func testSendReadyToJsSkipsSemaphoreWaitWhenNotArmed() {
        let testPlugin = RealSendReadyCapacitorUpdaterPlugin()
        testPlugin.setAppReadyTimeoutForTesting(2000)
        testPlugin.resetSemaphoreWaitTestingStateForTesting()
        let bundle = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "builtin",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: ""
        )

        let expectation = expectation(description: "appReady without wait")
        testPlugin.sendReadyToJs(current: bundle, msg: "disabled")

        DispatchQueue.global().async {
            for _ in 0..<400 {
                if testPlugin.notifiedEventNames.contains("appReady") {
                    expectation.fulfill()
                    return
                }
                Thread.sleep(forTimeInterval: 0.025)
            }
        }

        wait(for: [expectation], timeout: 5.0)
        XCTAssertFalse(testPlugin.didEnterSemaphoreWaitForTestingState)
        XCTAssertEqual(testPlugin.notifiedEventPayloads["appReady"]?["status"] as? String, "disabled")
        XCTAssertFalse(testPlugin.isPendingNotifyAppReadyForTesting)
    }

    func testSendReadyToJsNotifiesAppReadyOnMainThread() {
        // CAPPlugin's listener storage is not thread-safe (ionic-team/capacitor#8157).
        // sendReadyToJs runs on a background queue, so appReady must hop to main.
        let testPlugin = RealSendReadyCapacitorUpdaterPlugin()
        testPlugin.resetSemaphoreWaitTestingStateForTesting()
        let bundle = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "builtin",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: ""
        )

        let expectation = expectation(description: "appReady notified")
        testPlugin.sendReadyToJs(current: bundle, msg: "update installed")

        DispatchQueue.global().async {
            for _ in 0..<40 {
                if testPlugin.notifiedEventNames.contains("appReady") {
                    expectation.fulfill()
                    return
                }
                Thread.sleep(forTimeInterval: 0.025)
            }
        }

        wait(for: [expectation], timeout: 2.0)
        XCTAssertEqual(testPlugin.appReadyNotifiedOnMainThread, true)
        XCTAssertEqual(testPlugin.appReadyRetainUntilConsumed, true)
    }

    @MainActor
    func testSendReadyToJsWaitsOnlyWhenArmed() async {
        let testPlugin = RealSendReadyCapacitorUpdaterPlugin()
        // The expected timeout logs synchronously before dispatching appReady to main.
        // Keep simulator log delivery out of the measured path.
        testPlugin.logger.level = .silent
        testPlugin.setAppReadyTimeoutForTesting(200)
        testPlugin.armPendingNotifyAppReadyForTesting()
        let bundle = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "builtin",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: ""
        )

        let expectation = expectation(description: "appReady after armed wait timeout")
        testPlugin.onAppReady = { expectation.fulfill() }
        let start = Date()
        testPlugin.sendReadyToJs(current: bundle, msg: "update installed")
        await fulfillment(of: [expectation], timeout: 3.0)
        XCTAssertTrue(testPlugin.didEnterSemaphoreWaitForTestingState)
        XCTAssertEqual(testPlugin.appReadyNotifiedOnMainThread, true)
        guard let notifiedAt = testPlugin.appReadyNotifiedAt else {
            return XCTFail("Missing appReady notification")
        }
        XCTAssertGreaterThanOrEqual(notifiedAt.timeIntervalSince(start), 0.15)
        XCTAssertFalse(testPlugin.isPendingNotifyAppReadyForTesting)
    }

    func testSendReadyToJsUnblocksWhenNotifyAppReadySignals() {
        let testPlugin = RealSendReadyCapacitorUpdaterPlugin()
        testPlugin.setAppReadyTimeoutForTesting(500)
        testPlugin.resetSemaphoreWaitTestingStateForTesting()
        testPlugin.armPendingNotifyAppReadyForTesting()
        let bundle = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "builtin",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: ""
        )

        let expectation = expectation(description: "appReady after notify")
        testPlugin.sendReadyToJs(current: bundle, msg: "update installed")

        DispatchQueue.global().async {
            // Wait until sendReadyToJs enters semaphoreWait. The armed flag is cleared
            // before the wait starts, so polling that flag can signal too early.
            for _ in 0..<400 {
                if testPlugin.didEnterSemaphoreWaitForTestingState {
                    break
                }
                Thread.sleep(forTimeInterval: 0.01)
            }
            XCTAssertTrue(testPlugin.didEnterSemaphoreWaitForTestingState)

            let signalStart = Date()
            // Simulate notifyAppReady signalling the semaphore.
            testPlugin.semaphoreReady.signal()

            for _ in 0..<80 {
                if let notifiedAt = testPlugin.appReadyNotifiedAt {
                    XCTAssertGreaterThanOrEqual(
                        notifiedAt.timeIntervalSince1970,
                        signalStart.timeIntervalSince1970
                    )
                    XCTAssertLessThan(notifiedAt.timeIntervalSince(signalStart), 0.5)
                    expectation.fulfill()
                    return
                }
                Thread.sleep(forTimeInterval: 0.025)
            }
        }

        wait(for: [expectation], timeout: 5.0)
        XCTAssertFalse(testPlugin.isPendingNotifyAppReadyForTesting)
    }

    func testClearPendingNotifyAppReadyPreventsWait() {
        let testPlugin = RealSendReadyCapacitorUpdaterPlugin()
        testPlugin.setAppReadyTimeoutForTesting(2000)
        testPlugin.armPendingNotifyAppReadyForTesting()
        testPlugin.clearPendingNotifyAppReadyForTesting()
        XCTAssertFalse(testPlugin.isPendingNotifyAppReadyForTesting)

        let bundle = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "builtin",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: ""
        )
        testPlugin.resetSemaphoreWaitTestingStateForTesting()
        let expectation = expectation(description: "appReady after clear is immediate")
        testPlugin.sendReadyToJs(current: bundle, msg: "disabled")
        DispatchQueue.global().async {
            for _ in 0..<400 {
                if testPlugin.notifiedEventNames.contains("appReady") {
                    expectation.fulfill()
                    return
                }
                Thread.sleep(forTimeInterval: 0.025)
            }
        }
        wait(for: [expectation], timeout: 5.0)
        XCTAssertFalse(testPlugin.didEnterSemaphoreWaitForTestingState)
    }

    func testReadyCallFromPreviousPageIsRejected() {
        XCTAssertTrue(CapacitorUpdaterPlugin.shouldAcceptReadyCall(guardArmed: false, expectedGeneration: 1, reportedGeneration: nil))
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldAcceptReadyCall(guardArmed: true, expectedGeneration: 2, reportedGeneration: nil))
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldAcceptReadyCall(guardArmed: true, expectedGeneration: 2, reportedGeneration: 1))
        XCTAssertTrue(CapacitorUpdaterPlugin.shouldAcceptReadyCall(guardArmed: true, expectedGeneration: 2, reportedGeneration: 2))
        let script = CapacitorUpdaterPlugin.readyGenerationScript(2)
        XCTAssertTrue(script.contains("window.__CAPGO_READY_GEN=2"))
        XCTAssertTrue(script.contains("cap.nativePromise"))
        XCTAssertFalse(script.contains("plugin.notifyAppReady="))
    }

    func testRunGetLatestWorkUsesUserInitiatedQoS() {
        let basePlugin = CapacitorUpdaterPlugin()
        let executed = expectation(description: "runGetLatestWork executed")
        var observedQoS: qos_class_t = QOS_CLASS_UNSPECIFIED

        basePlugin.runGetLatestWork {
            observedQoS = qos_class_self()
            executed.fulfill()
        }

        wait(for: [executed], timeout: 5.0)
        XCTAssertGreaterThanOrEqual(observedQoS.rawValue, QOS_CLASS_USER_INITIATED.rawValue)
        XCTAssertNotEqual(observedQoS, QOS_CLASS_BACKGROUND)
    }

    private func startBackgroundCheck(
        _ updater: CoalescingDownloadCapgoUpdater,
        plugin: ConcurrentDownloadCapacitorUpdaterPlugin,
        waitingFor downloadEntered: OnceSignal
    ) {
        // Hold the background caller just before its version snapshot. This keeps slow
        // update checks outside the five-second window for the two transfers to join.
        let backgroundReady = expectation(description: "background version validated")
        let firstValidation = OnceSignal()
        updater.onVersionValidated = {
            guard firstValidation.signal() else { return }
            backgroundReady.fulfill()
            XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)
        }
        plugin.backgroundDownload()
        wait(for: [backgroundReady], timeout: 5.0)
    }

    func testConcurrentJsDownloadAndBackgroundDownloadCoalesceWithoutDeletingActiveBundle() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let downloadEntered = OnceSignal()
        let waiterJoined = OnceSignal()
        let allowDownloadFinish = OnceSignal()
        let backgroundFinished = expectation(description: "backgroundDownload finished")
        let jsDownloadFinished = expectation(description: "JS download resolved")

        let current = BundleInfo(
            id: "current-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "current-checksum"
        )
        let inFlightDownloading = BundleInfo(
            id: "in-flight-id",
            version: "2.0.0",
            status: .DOWNLOADING,
            downloaded: Date(),
            checksum: ""
        )
        let completedBundle = BundleInfo(
            id: "fresh-id",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "abc123"
        )
        let latest = AppVersion()
        latest.version = "2.0.0"
        latest.url = "https://example.com/update-2.0.0.zip"
        latest.checksum = "abc123"

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.downloadedBundleValue = completedBundle
        updater.onDownloadStart = {
            updater.existingBundleValue = inFlightDownloading
            downloadEntered.signal()
            _ = allowDownloadFinish.wait(timeout: .now() + 5.0)
            updater.existingBundleValue = completedBundle
        }
        updater.onSetNextBundle = {
            backgroundFinished.fulfill()
        }

        let concurrentPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        concurrentPlugin.implementation = updater
        concurrentPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        concurrentPlugin.setUpdateUrlForTesting("https://example.com/channel")
        concurrentPlugin.onCoalesceWaiterJoinedForTesting = { version in
            if version == "2.0.0" {
                waiterJoined.signal()
            }
        }

        var resolvedId: String?
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "coalesce-js-download",
            options: [
                "url": "https://example.com/update-2.0.0.zip",
                "version": "2.0.0",
                "checksum": "abc123"
            ],
            success: { result, _ in
                resolvedId = result?.data?["id"] as? String
                jsDownloadFinished.fulfill()
            },
            error: { error in
                XCTFail("JS download should coalesce and succeed: \(error?.message ?? "unknown")")
                jsDownloadFinished.fulfill()
            }
        ))

        startBackgroundCheck(updater, plugin: concurrentPlugin, waitingFor: downloadEntered)
        concurrentPlugin.download(call)
        XCTAssertEqual(waiterJoined.wait(timeout: .now() + 5.0), .success)
        allowDownloadFinish.signal()

        wait(for: [jsDownloadFinished, backgroundFinished], timeout: 5.0)
        XCTAssertEqual(resolvedId, "fresh-id")
        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(updater.deleteCalls, 0)
        XCTAssertEqual(updater.lastSetNextBundleId, "fresh-id")
    }

    func testCoalescedDownloadPropagatesErrorAndClearsInFlightSlotForRetry() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let downloadEntered = OnceSignal()
        let waiterJoined = OnceSignal()
        let allowFailure = OnceSignal()
        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = BundleInfo(
            id: "current-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "current-checksum"
        )
        updater.downloadedBundleValue = nil
        updater.onDownloadStart = {
            downloadEntered.signal()
            _ = allowFailure.wait(timeout: .now() + 5.0)
        }

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.onCoalesceWaiterJoinedForTesting = { version in
            if version == "3.0.0" {
                waiterJoined.signal()
            }
        }

        let firstDone = expectation(description: "first download failed")
        let secondDone = expectation(description: "coalesced download failed")
        var firstFailed = false
        var secondFailed = false

        DispatchQueue.global(qos: .userInitiated).async {
            do {
                _ = try testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/update-3.0.0.zip",
                    version: "3.0.0",
                    sessionKey: "",
                    checksum: "abc123",
                    manifestEntries: nil
                )
            } catch {
                firstFailed = true
            }
            firstDone.fulfill()
        }

        XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)

        DispatchQueue.global(qos: .userInitiated).async {
            do {
                _ = try testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/update-3.0.0.zip",
                    version: "3.0.0",
                    sessionKey: "",
                    checksum: "abc123",
                    manifestEntries: nil
                )
            } catch {
                secondFailed = true
            }
            secondDone.fulfill()
        }

        XCTAssertEqual(waiterJoined.wait(timeout: .now() + 5.0), .success)
        allowFailure.signal()
        wait(for: [firstDone, secondDone], timeout: 5.0)

        XCTAssertTrue(firstFailed)
        XCTAssertTrue(secondFailed)
        XCTAssertEqual(updater.downloadCalls, 1)

        // Slot must be cleared so a subsequent retry executes cleanly.
        let recovered = BundleInfo(
            id: "recovered-id",
            version: "3.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "abc123"
        )
        updater.downloadedBundleValue = recovered
        updater.onDownloadStart = nil

        let retryBundle = try testPlugin.downloadBundleForTesting(
            urlString: "https://example.com/update-3.0.0.zip",
            version: "3.0.0",
            sessionKey: "",
            checksum: "abc123",
            manifestEntries: nil
        )
        XCTAssertEqual(retryBundle.getId(), "recovered-id")
        XCTAssertEqual(updater.downloadCalls, 2)
    }

    func testCoalescedDownloadEnforcesHttpsOnlyForJoiningZipAndManifestCallers() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let downloadEntered = OnceSignal()
        let allowFinish = OnceSignal()

        let completedBundle = BundleInfo(
            id: "secure-id",
            version: "4.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "abc123"
        )
        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.httpsOnly = true
        updater.downloadedBundleValue = completedBundle
        updater.onDownloadStart = {
            downloadEntered.signal()
            _ = allowFinish.wait(timeout: .now() + 5.0)
        }

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        var waiterJoinedCount = 0
        testPlugin.onCoalesceWaiterJoinedForTesting = { _ in
            waiterJoinedCount += 1
        }

        let firstDone = expectation(description: "https download succeeded")
        DispatchQueue.global(qos: .userInitiated).async {
            defer { firstDone.fulfill() }
            do {
                let bundle = try testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/update-4.0.0.zip",
                    version: "4.0.0",
                    sessionKey: "",
                    checksum: "abc123",
                    manifestEntries: nil
                )
                XCTAssertEqual(bundle.getId(), "secure-id")
            } catch {
                XCTFail("HTTPS download should succeed: \(error.localizedDescription)")
            }
        }

        XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)

        // Plain HTTP zip caller must fail httpsOnly before joining the in-flight HTTPS download.
        XCTAssertThrowsError(
            try testPlugin.downloadBundleForTesting(
                urlString: "http://example.com/update-4.0.0.zip",
                version: "4.0.0",
                sessionKey: "",
                checksum: "abc123",
                manifestEntries: nil
            )
        ) { error in
            XCTAssertEqual((error as NSError).code, 7)
        }

        // Manifest caller containing a plain HTTP entry URL must also fail httpsOnly before joining.
        let insecureManifest = [
            ManifestEntry(
                file_name: "index.html",
                file_hash: "deadbeef",
                download_url: "http://example.com/index.html"
            )
        ]
        XCTAssertThrowsError(
            try testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/manifest-4.0.0",
                version: "4.0.0",
                sessionKey: "",
                checksum: "",
                manifestEntries: insecureManifest
            )
        ) { error in
            XCTAssertEqual((error as NSError).code, 7)
        }

        XCTAssertEqual(waiterJoinedCount, 0)
        allowFinish.signal()
        wait(for: [firstDone], timeout: 5.0)
    }

    func testConcurrentManifestAndZipDownloadsSerializeWithoutDeletingCompletedBundle() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let manifestEntered = OnceSignal()
        let waiterJoined = OnceSignal()
        let allowManifestFinish = OnceSignal()

        let current = BundleInfo(
            id: "current-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "current-checksum"
        )
        let manifestBundle = BundleInfo(
            id: "manifest-id",
            version: "5.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: ""
        )
        let zipBundle = BundleInfo(
            id: "zip-id",
            version: "5.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "zip-checksum"
        )
        let latest = AppVersion()
        latest.version = "5.0.0"
        latest.url = "https://example.com/update-5.0.0.zip"
        latest.checksum = "zip-checksum"

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.downloadedManifestBundleValue = manifestBundle
        updater.downloadedBundleValue = zipBundle
        updater.onManifestDownloadStart = {
            updater.existingBundleValue = BundleInfo(
                id: "manifest-id",
                version: "5.0.0",
                status: .DOWNLOADING,
                downloaded: Date(),
                checksum: ""
            )
            manifestEntered.signal()
            XCTAssertEqual(allowManifestFinish.wait(timeout: .now() + 5.0), .success)
            updater.existingBundleValue = manifestBundle
        }
        let backgroundFinished = expectation(description: "background zip download finished")
        updater.onSetNextBundle = {
            backgroundFinished.fulfill()
        }

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        testPlugin.onCoalesceWaiterJoinedForTesting = { version in
            if version == "5.0.0" {
                waiterJoined.signal()
            }
        }

        let manifestDone = expectation(description: "manifest download finished")
        var manifestResultId: String?
        let manifest = [
            ManifestEntry(
                file_name: "index.html",
                file_hash: "file-hash-1",
                download_url: "https://example.com/index.html"
            )
        ]

        startBackgroundCheck(updater, plugin: testPlugin, waitingFor: manifestEntered)
        DispatchQueue.global(qos: .userInitiated).async {
            defer { manifestDone.fulfill() }
            do {
                let bundle = try testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/manifest-5.0.0",
                    version: "5.0.0",
                    sessionKey: "",
                    checksum: "",
                    manifestEntries: manifest
                )
                manifestResultId = bundle.getId()
            } catch {
                XCTFail("Manifest download should succeed: \(error.localizedDescription)")
            }
        }

        XCTAssertEqual(manifestEntered.wait(timeout: .now() + 5.0), .success)

        XCTAssertEqual(waiterJoined.wait(timeout: .now() + 5.0), .success)
        XCTAssertEqual(updater.downloadCalls, 0)

        allowManifestFinish.signal()
        wait(for: [manifestDone, backgroundFinished], timeout: 5.0)

        XCTAssertEqual(manifestResultId, "manifest-id")
        XCTAssertEqual(updater.manifestDownloadCalls, 1)
        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(updater.deleteCalls, 0)
        XCTAssertEqual(updater.lastSetNextBundleId, "zip-id")
    }

    func testConcurrentManifestDownloadsCoalesceOnlyWhenManifestMatches() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        let manifestA = [
            ManifestEntry(file_name: "index.html.br", file_hash: "hash-index", download_url: "https://cdn-a.example.com/index.html.br"),
            ManifestEntry(file_name: "app.js", file_hash: "hash-app", download_url: "https://cdn-a.example.com/app.js")
        ]
        let manifestAEquivalent = [
            ManifestEntry(file_name: "app.js", file_hash: "hash-app", download_url: "https://cdn-b.example.com/app.js?sig=2"),
            ManifestEntry(file_name: "index.html", file_hash: "hash-index", download_url: "https://cdn-b.example.com/index.html?sig=2")
        ]
        let manifestB = [
            ManifestEntry(file_name: "index.html", file_hash: "different-hash", download_url: "https://cdn-a.example.com/index.html")
        ]

        // 1. Equivalent manifests coalesce into a single download.
        do {
            let manifestEntered = OnceSignal()
            let waiterJoined = OnceSignal()
            let allowFinish = OnceSignal()

            let updater = CoalescingDownloadCapgoUpdater()
            updater.setLogger(testLogger)
            updater.downloadedManifestBundleValue = BundleInfo(
                id: "manifest-shared",
                version: "6.0.0",
                status: .PENDING,
                downloaded: Date(),
                checksum: ""
            )
            updater.onManifestDownloadStart = {
                manifestEntered.signal()
                _ = allowFinish.wait(timeout: .now() + 5.0)
            }

            let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
            testPlugin.implementation = updater
            testPlugin.onCoalesceWaiterJoinedForTesting = { _ in waiterJoined.signal() }

            let firstDone = expectation(description: "first matching manifest finished")
            let secondDone = expectation(description: "second matching manifest finished")
            var secondId: String?

            DispatchQueue.global(qos: .userInitiated).async {
                defer { firstDone.fulfill() }
                _ = try? testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/m",
                    version: "6.0.0",
                    sessionKey: "",
                    checksum: "",
                    manifestEntries: manifestA
                )
            }
            XCTAssertEqual(manifestEntered.wait(timeout: .now() + 5.0), .success)

            DispatchQueue.global(qos: .userInitiated).async {
                defer { secondDone.fulfill() }
                secondId = try? testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/m",
                    version: "6.0.0",
                    sessionKey: "",
                    checksum: "",
                    manifestEntries: manifestAEquivalent
                ).getId()
            }
            XCTAssertEqual(waiterJoined.wait(timeout: .now() + 5.0), .success)
            allowFinish.signal()
            wait(for: [firstDone, secondDone], timeout: 5.0)

            XCTAssertEqual(secondId, "manifest-shared")
            XCTAssertEqual(updater.manifestDownloadCalls, 1)
        }

        // 2. Different manifests for the same version serialize and both execute.
        do {
            let manifestEntered = OnceSignal()
            let waiterJoined = OnceSignal()
            let allowFinish = OnceSignal()

            let updater = CoalescingDownloadCapgoUpdater()
            updater.setLogger(testLogger)
            updater.manifestDownloadBundles = [
                BundleInfo(id: "manifest-a", version: "6.0.1", status: .PENDING, downloaded: Date(), checksum: ""),
                BundleInfo(id: "manifest-b", version: "6.0.1", status: .PENDING, downloaded: Date(), checksum: "")
            ]
            updater.onManifestDownloadStart = {
                if manifestEntered.signal() {
                    _ = allowFinish.wait(timeout: .now() + 5.0)
                }
            }

            let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
            testPlugin.implementation = updater
            testPlugin.onCoalesceWaiterJoinedForTesting = { _ in waiterJoined.signal() }

            let firstDone = expectation(description: "manifest A finished")
            let secondDone = expectation(description: "manifest B finished")
            var firstId: String?
            var secondId: String?

            DispatchQueue.global(qos: .userInitiated).async {
                defer { firstDone.fulfill() }
                firstId = try? testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/m",
                    version: "6.0.1",
                    sessionKey: "",
                    checksum: "",
                    manifestEntries: manifestA
                ).getId()
            }
            XCTAssertEqual(manifestEntered.wait(timeout: .now() + 5.0), .success)

            DispatchQueue.global(qos: .userInitiated).async {
                defer { secondDone.fulfill() }
                secondId = try? testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/m",
                    version: "6.0.1",
                    sessionKey: "",
                    checksum: "",
                    manifestEntries: manifestB
                ).getId()
            }
            XCTAssertEqual(waiterJoined.wait(timeout: .now() + 5.0), .success)
            XCTAssertEqual(updater.manifestDownloadCalls, 1)

            allowFinish.signal()
            wait(for: [firstDone, secondDone], timeout: 5.0)

            XCTAssertEqual(firstId, "manifest-a")
            XCTAssertEqual(secondId, "manifest-b")
            XCTAssertEqual(updater.manifestDownloadCalls, 2)
        }
    }

    func testBackgroundDownloadWithMissingChecksumCleansStaleIncompleteBundleOnlyWhenIdle() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        // 1. Idle: stale DOWNLOADING bundle is cleaned before reporting checksum_required.
        do {
            let stale = makeOnlyDownloadBundle(id: "stale-id", status: .DOWNLOADING, checksum: "")
            let (testPlugin, implementation) = makeAtBackgroundPlugin(existing: stale)
            implementation.setLogger(testLogger)
            implementation.latestResponse.checksum = ""

            testPlugin.backgroundDownload()

            XCTAssertEqual(implementation.deleteCalls, 1)
            XCTAssertEqual(implementation.lastDeletedId, "stale-id")
            XCTAssertTrue(implementation.sentStatsActions.contains("checksum_required"))
        }

        // 2. Active in-flight download: checksum-less background response does not delete it.
        do {
            let downloadEntered = OnceSignal()
            let allowFinish = OnceSignal()

            let current = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "cur")
            let inFlight = BundleInfo(id: "active-id", version: "7.0.0", status: .DOWNLOADING, downloaded: Date(), checksum: "")
            let completed = BundleInfo(id: "active-id", version: "7.0.0", status: .PENDING, downloaded: Date(), checksum: "abc123")
            let latest = AppVersion()
            latest.version = "7.0.0"
            latest.url = "https://example.com/update-7.0.0.zip"
            latest.checksum = ""

            let updater = CoalescingDownloadCapgoUpdater()
            updater.setLogger(testLogger)
            updater.currentBundleValue = current
            updater.latestResponse = latest
            updater.downloadedBundleValue = completed
            updater.onDownloadStart = {
                updater.existingBundleValue = inFlight
                downloadEntered.signal()
                _ = allowFinish.wait(timeout: .now() + 5.0)
                updater.existingBundleValue = completed
            }

            let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
            testPlugin.implementation = updater
            testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
            testPlugin.setUpdateUrlForTesting("https://example.com/channel")

            let bgDone = expectation(description: "background checksum_required completed")
            testPlugin.onSendReadyToJs = { msg in
                if msg == "Checksum required" {
                    bgDone.fulfill()
                }
            }

            let jsDone = expectation(description: "active JS download finished")
            DispatchQueue.global(qos: .userInitiated).async {
                defer { jsDone.fulfill() }
                _ = try? testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/update-7.0.0.zip",
                    version: "7.0.0",
                    sessionKey: "",
                    checksum: "abc123",
                    manifestEntries: nil
                )
            }
            XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)

            testPlugin.backgroundDownload()
            wait(for: [bgDone], timeout: 5.0)
            XCTAssertEqual(updater.deleteCalls, 0)
            XCTAssertTrue(updater.sentStatsActions.contains("checksum_required"))

            allowFinish.signal()
            wait(for: [jsDone], timeout: 5.0)
        }
    }

    func testBackgroundDownloadDoesNotRegressAlreadyActiveBundleToPending() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let downloadEntered = OnceSignal()
        let waiterJoined = OnceSignal()
        let allowFinish = OnceSignal()

        let initialCurrent = BundleInfo(
            id: "old-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "old-checksum"
        )
        let downloaded = BundleInfo(
            id: "active-2.0.0",
            version: "2.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "abc123"
        )
        let activated = BundleInfo(
            id: "active-2.0.0",
            version: "2.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "abc123"
        )
        let latest = AppVersion()
        latest.version = "2.0.0"
        latest.url = "https://example.com/update-2.0.0.zip"
        latest.checksum = "abc123"

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = initialCurrent
        updater.latestResponse = latest
        updater.downloadedBundleValue = downloaded
        updater.onDownloadStart = {
            downloadEntered.signal()
            _ = allowFinish.wait(timeout: .now() + 5.0)
            // Simulate JS activating and confirming the bundle before backgroundDownload queues next.
            updater.currentBundleValue = activated
        }

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        testPlugin.onCoalesceWaiterJoinedForTesting = { _ in waiterJoined.signal() }

        let bgDone = expectation(description: "backgroundDownload skipped queueing active bundle")
        testPlugin.onSendReadyToJs = { msg in
            if msg == "No need to update" {
                bgDone.fulfill()
            }
        }

        let jsDone = expectation(description: "JS download finished")
        DispatchQueue.global(qos: .userInitiated).async {
            defer { jsDone.fulfill() }
            _ = try? testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/update-2.0.0.zip",
                version: "2.0.0",
                sessionKey: "",
                checksum: "abc123",
                manifestEntries: nil
            )
        }
        XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)

        DispatchQueue.global(qos: .userInitiated).async {
            testPlugin.backgroundDownload()
        }
        XCTAssertEqual(waiterJoined.wait(timeout: .now() + 5.0), .success)
        allowFinish.signal()

        wait(for: [jsDone, bgDone], timeout: 5.0)
        XCTAssertEqual(updater.setNextBundleCalls, 0)
        XCTAssertEqual(updater.getCurrentBundle().getStatus(), BundleStatus.SUCCESS.storedValue)
    }

    func testCoalescedDownloadRequiresExactVersionMatchAndValidSessionKey() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        // 1. Whitespace-differing version strings serialize instead of sharing a mismatched version.
        do {
            let downloadEntered = OnceSignal()
            let allowFinish = OnceSignal()

            let updater = CoalescingDownloadCapgoUpdater()
            updater.setLogger(testLogger)
            updater.zipDownloadBundles = [
                BundleInfo(id: "padded-id", version: " 8.0.0 ", status: .PENDING, downloaded: Date(), checksum: "abc123"),
                BundleInfo(id: "trimmed-id", version: "8.0.0", status: .PENDING, downloaded: Date(), checksum: "abc123")
            ]
            updater.onDownloadStart = {
                if downloadEntered.signal() {
                    XCTAssertEqual(allowFinish.wait(timeout: .now() + 5.0), .success)
                }
            }

            let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
            testPlugin.logger = testLogger
            testPlugin.implementation = updater
            let joined = XCTestExpectation(description: "trimmed version joined the padded transfer")
            testPlugin.onCoalesceWaiterJoinedForTesting = { version in
                XCTAssertEqual(version, "8.0.0")
                XCTAssertEqual(updater.zipTransferEvents, ["start 0"])
                joined.fulfill()
                allowFinish.signal()
            }

            let firstDone = XCTestExpectation(description: "padded version finished")
            DispatchQueue.global(qos: .userInitiated).async {
                defer { firstDone.fulfill() }
                let first = try? testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/update-8.0.0.zip",
                    version: " 8.0.0 ",
                    sessionKey: "",
                    checksum: "abc123",
                    manifestEntries: nil
                )
                XCTAssertEqual(first?.getVersionName(), " 8.0.0 ")
            }
            guard downloadEntered.wait(timeout: .now() + 5.0) == .success else {
                allowFinish.signal()
                XCTFail("The padded version did not start downloading")
                wait(for: [firstDone], timeout: 5.0)
                return
            }

            // A dedicated thread can join even when the global pool is occupied by the owner.
            let secondDone = XCTestExpectation(description: "trimmed version finished")
            Thread.detachNewThread {
                defer { secondDone.fulfill() }
                let second = try? testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/update-8.0.0.zip",
                    version: "8.0.0",
                    sessionKey: "",
                    checksum: "abc123",
                    manifestEntries: nil
                )
                XCTAssertEqual(second?.getVersionName(), "8.0.0")
            }
            defer { allowFinish.signal() }
            guard XCTWaiter.wait(for: [joined, firstDone, secondDone], timeout: 5.0) == .completed else {
                return XCTFail("Expected both exact-version downloads to complete after joining")
            }
            XCTAssertEqual(updater.zipTransferEvents, ["start 0", "finish 0", "start 1", "finish 1"])
            XCTAssertEqual(updater.downloadCalls, 2)
        }

        // 2. Undecodable sessionKey fails immediately even when a valid encrypted download is in flight.
        do {
            let publicKeyPem = "-----BEGIN RSA PUBLIC KEY-----\nMIIBCgKCAQEAqJikYizowR4jGct5Uv8NdTjc+oXdnSp+I/P27huEx/eHTP+UQRIR\nv6cYq2d9wOCU5qZpyf4P7u5qibvfWM+Db2L9FS6zjLrFxaKIVk4bnixHEkzFEwJ4\nlIWq2cuwyVpdwriXvKRTen1bxslJHDKSkRAZX/u2rS+lbfs5k//2FBnVXK2aNGIv\nI3Kl9bHl4xhnwe1CAahX+5j4mB50jrGJEYU/Ocp9gGHwwm4+smJhJRw8d6060dRY\nSmoGQ34X4J4jO16Wln26TGNaSA0iBPVJt82MvO1FJJJFMAuIJDQfbysIKYFBWlBA\n2OCmylv7cVls7DdUCiDIWbzNefCZa3RyBwIDAQAB\n-----END RSA PUBLIC KEY-----"
            let encryptedChecksumHex = "05d6d98e02793a420054175330ffdad7bf0bbf64459829341663ca59c9ee2ef278ab8291b6d094410fbdd25d4bf40528d965d8b4fad590daf212b0d309602f895b3bbcd492e7fd42783fbfe23afa70370afa9e6c6a0a606dc12ecbc2c14c6d7bde8e008b378c9dbe4d269626ecb2475c6ab86e8f9ea183352bad4439fd561273b8fa75799382b4dc99d16172793ac200c5f885c9f5e91527afe2b95b0d0c6a9bcd8ce12897a7aff0c4901551f444396ba059d9adf4805719a86529ccc77cbaae58f6456eeeb44b936443b37a40e3b86ec883e4d58b16fb5dc1059171d4149568d42cda2ba474dcea82d706a8d89b55620c5fbac3d719922ee6753ff05f0d2bc8"
            let expectedDecryptedChecksum = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
            let encryptedSessionKeyHex = "371cabdcb9827ffbc75fa978701d4bb5751fbdbddc0f46b6670c10f4529a0d212ecebd1460b5aecda16fe3a13f14cfbc48da3768db978b93acc1e707fa7eab54ffc13062601eb2bce6a8f17bd0faa042cc44660f8f7235451c96860977abb57bfe031e01a21787d21fcc2f9bdf9f9fba07a8ab089db417bd0443633accbdad56d4a8ec0a1d3d35c7aafd163bd5f1b96fd94791911b2fe7f4561038dd9350ad703839281da43f07b06c78418e6af3530dc78d1fb9d4467ab2c83d745f01f051431cfbd70c8cad6db2f3153759e5bed6045a7e1b316d18a6aa06a1af38277e1daca559c5f1dc887268c1ff19b51199a51e948fcc9cb9de8be0a05d2fd90c1d1988"
            var encryptedKeyBytes = Data()
            var hexIndex = encryptedSessionKeyHex.startIndex
            while hexIndex < encryptedSessionKeyHex.endIndex {
                let nextIndex = encryptedSessionKeyHex.index(hexIndex, offsetBy: 2)
                let byte = try XCTUnwrap(UInt8(encryptedSessionKeyHex[hexIndex..<nextIndex], radix: 16))
                encryptedKeyBytes.append(byte)
                hexIndex = nextIndex
            }
            let validSessionKey = "\(Data(repeating: 0x11, count: 16).base64EncodedString()):\(encryptedKeyBytes.base64EncodedString())"

            let downloadEntered = OnceSignal()
            let allowFinish = OnceSignal()

            let updater = CoalescingDownloadCapgoUpdater()
            updater.setLogger(testLogger)
            updater.setPublicKey(publicKeyPem)
            updater.downloadedBundleValue = BundleInfo(
                id: "encrypted-id",
                version: "8.1.0",
                status: .PENDING,
                downloaded: Date(),
                checksum: expectedDecryptedChecksum
            )
            updater.onDownloadStart = {
                downloadEntered.signal()
                _ = allowFinish.wait(timeout: .now() + 5.0)
            }

            let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
            testPlugin.implementation = updater
            var waiterJoinedCount = 0
            testPlugin.onCoalesceWaiterJoinedForTesting = { _ in waiterJoinedCount += 1 }

            let ownerDone = expectation(description: "encrypted owner finished")
            DispatchQueue.global(qos: .userInitiated).async {
                defer { ownerDone.fulfill() }
                do {
                    let bundle = try testPlugin.downloadBundleForTesting(
                        urlString: "https://example.com/update-8.1.0.zip",
                        version: "8.1.0",
                        sessionKey: validSessionKey,
                        checksum: encryptedChecksumHex,
                        manifestEntries: nil
                    )
                    XCTAssertEqual(bundle.getId(), "encrypted-id")
                } catch {
                    XCTFail("Valid encrypted download should succeed: \(error.localizedDescription)")
                }
            }
            XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)

            XCTAssertThrowsError(
                try testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/update-8.1.0.zip",
                    version: "8.1.0",
                    sessionKey: "not-base64:not-a-valid-key",
                    checksum: encryptedChecksumHex,
                    manifestEntries: nil
                )
            )
            XCTAssertEqual(waiterJoinedCount, 0)

            allowFinish.signal()
            wait(for: [ownerDone], timeout: 5.0)
        }
    }

    func testBackgroundDownloadSerializesDifferingManifestEvenAfterInFlightPersistsPending() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let manifestEntered = OnceSignal()
        let waiterJoined = OnceSignal()
        let allowFinish = OnceSignal()

        let current = BundleInfo(
            id: "current-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "cur"
        )
        let manifestABundle = BundleInfo(
            id: "manifest-a-pending",
            version: "8.2.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: ""
        )
        let manifestBBundle = BundleInfo(
            id: "manifest-b-pending",
            version: "8.2.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: ""
        )
        let manifestA = [
            ManifestEntry(file_name: "index.html", file_hash: "hash-a", download_url: "https://example.com/a/index.html")
        ]
        let manifestB = [
            ManifestEntry(file_name: "index.html", file_hash: "hash-b", download_url: "https://example.com/b/index.html")
        ]

        let latest = AppVersion()
        latest.version = "8.2.0"
        latest.url = "https://example.com/manifest-8.2.0"
        latest.manifest = manifestB

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.manifestDownloadBundles = [manifestABundle, manifestBBundle]
        updater.onManifestDownloadStart = {
            if manifestEntered.signal() {
                // Simulate downloadManifest persisting PENDING before the in-flight slot is released.
                updater.existingBundleValue = manifestABundle
                _ = allowFinish.wait(timeout: .now() + 5.0)
            }
        }
        let bgFinished = expectation(description: "background downloaded manifest B")
        updater.onSetNextBundle = {
            bgFinished.fulfill()
        }

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        testPlugin.onCoalesceWaiterJoinedForTesting = { _ in waiterJoined.signal() }

        let jsDone = expectation(description: "JS manifest A finished")
        DispatchQueue.global(qos: .userInitiated).async {
            defer { jsDone.fulfill() }
            _ = try? testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/manifest-8.2.0",
                version: "8.2.0",
                sessionKey: "",
                checksum: "",
                manifestEntries: manifestA
            )
        }
        XCTAssertEqual(manifestEntered.wait(timeout: .now() + 5.0), .success)

        testPlugin.backgroundDownload()
        XCTAssertEqual(waiterJoined.wait(timeout: .now() + 5.0), .success)
        XCTAssertEqual(updater.manifestDownloadCalls, 1)

        allowFinish.signal()
        wait(for: [jsDone, bgFinished], timeout: 5.0)

        XCTAssertEqual(updater.manifestDownloadCalls, 2)
        XCTAssertEqual(updater.lastSetNextBundleId, "manifest-b-pending")
    }

    func testCoalescedDownloadRetriesDifferentSourceUrlAfterLeaderFailure() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let downloadEntered = OnceSignal()
        let waiterJoined = OnceSignal()
        let allowFailure = OnceSignal()

        let recovered = BundleInfo(
            id: "fallback-url-id",
            version: "9.0.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "abc123"
        )
        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.zipDownloadBundles = [nil, recovered]
        updater.onDownloadStart = {
            if downloadEntered.signal() {
                _ = allowFailure.wait(timeout: .now() + 5.0)
            }
        }

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.onCoalesceWaiterJoinedForTesting = { _ in waiterJoined.signal() }

        let firstDone = expectation(description: "first URL failed")
        let secondDone = expectation(description: "different URL retried and succeeded")
        var firstFailed = false
        var secondId: String?

        DispatchQueue.global(qos: .userInitiated).async {
            defer { firstDone.fulfill() }
            do {
                _ = try testPlugin.downloadBundleForTesting(
                    urlString: "https://cdn-a.example.com/update-9.0.0.zip",
                    version: "9.0.0",
                    sessionKey: "",
                    checksum: "abc123",
                    manifestEntries: nil
                )
            } catch {
                firstFailed = true
            }
        }
        XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)

        DispatchQueue.global(qos: .userInitiated).async {
            defer { secondDone.fulfill() }
            secondId = try? testPlugin.downloadBundleForTesting(
                urlString: "https://cdn-b.example.com/update-9.0.0.zip",
                version: "9.0.0",
                sessionKey: "",
                checksum: "abc123",
                manifestEntries: nil
            ).getId()
        }
        XCTAssertEqual(waiterJoined.wait(timeout: .now() + 5.0), .success)
        allowFailure.signal()
        wait(for: [firstDone, secondDone], timeout: 5.0)

        XCTAssertTrue(firstFailed)
        XCTAssertEqual(secondId, "fallback-url-id")
        XCTAssertEqual(updater.downloadCalls, 2)
    }

    func testBackgroundDownloadRejectsRetainedErrorBundleEvenWhileJsDownloadsSameVersion() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let downloadEntered = OnceSignal()
        let allowFinish = OnceSignal()

        let current = BundleInfo(
            id: "current-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "cur"
        )
        let retainedError = BundleInfo(
            id: "failed-9.1.0",
            version: "9.1.0",
            status: .ERROR,
            downloaded: Date(),
            checksum: "abc123"
        )
        let jsBundle = BundleInfo(
            id: "js-9.1.0",
            version: "9.1.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "abc123"
        )
        let latest = AppVersion()
        latest.version = "9.1.0"
        latest.url = "https://example.com/update-9.1.0.zip"
        latest.checksum = "abc123"

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.existingBundleValue = retainedError
        updater.latestResponse = latest
        updater.downloadedBundleValue = jsBundle
        updater.onDownloadStart = {
            downloadEntered.signal()
            XCTAssertEqual(allowFinish.wait(timeout: .now() + 5.0), .success, "JS must remain in flight until rejection")
        }

        // Check the retained error inline while the JS download is paused on its worker.
        let testPlugin = InlineBackgroundCheckPlugin()
        testPlugin.logger = testLogger
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        let jsDone = expectation(description: "JS download succeeded")
        DispatchQueue.global(qos: .userInitiated).async {
            defer { jsDone.fulfill() }
            let downloaded = try? testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/update-9.1.0.zip",
                version: "9.1.0",
                sessionKey: "",
                checksum: "abc123",
                manifestEntries: nil
            )
            XCTAssertEqual(downloaded?.getId(), "js-9.1.0")
        }
        XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)

        testPlugin.backgroundDownload()
        XCTAssertEqual(testPlugin.readyMessages, ["Latest version is in error state. Aborting update."])
        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(updater.setNextBundleCalls, 0)

        allowFinish.signal()
        wait(for: [jsDone], timeout: 5.0)
    }

    func testBackgroundDownloadDoesNotReuseMismatchedCompletedManifestBundle() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        let current = BundleInfo(
            id: "current-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "cur"
        )
        let manifestABundle = BundleInfo(
            id: "manifest-a-id",
            version: "9.2.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: ""
        )
        let manifestBBundle = BundleInfo(
            id: "manifest-b-id",
            version: "9.2.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: ""
        )
        let manifestA = [
            ManifestEntry(
                file_name: "index.html",
                file_hash: "hash-manifest-a",
                download_url: "https://example.com/a/index.html"
            )
        ]
        let manifestB = [
            ManifestEntry(
                file_name: "index.html",
                file_hash: "hash-manifest-b",
                download_url: "https://example.com/b/index.html"
            )
        ]

        let latest = AppVersion()
        latest.version = "9.2.0"
        latest.url = "https://example.com/manifest-9.2.0"
        latest.manifest = manifestB

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.manifestDownloadBundles = [manifestABundle, manifestBBundle]

        let testPlugin = InlineBackgroundCheckPlugin()
        testPlugin.logger = testLogger
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        let jsBundle = try testPlugin.downloadBundleForTesting(
            urlString: "https://example.com/manifest-9.2.0",
            version: "9.2.0",
            sessionKey: "",
            checksum: "",
            manifestEntries: manifestA
        )
        XCTAssertEqual(jsBundle.getId(), "manifest-a-id")
        XCTAssertEqual(updater.manifestDownloadCalls, 1)
        updater.existingBundleValue = manifestABundle

        let queued = "update downloaded, will install next background"
        testPlugin.backgroundDownload()
        XCTAssertEqual(testPlugin.readyMessages, [queued])

        XCTAssertEqual(updater.manifestDownloadCalls, 2)
        XCTAssertEqual(updater.lastSetNextBundleId, "manifest-b-id")

        // A subsequent backgroundDownload requesting the same manifest B should reuse it.
        updater.existingBundleValue = manifestBBundle
        testPlugin.backgroundDownload()
        XCTAssertEqual(testPlugin.readyMessages, [queued, queued])

        XCTAssertEqual(updater.manifestDownloadCalls, 2)
        XCTAssertEqual(updater.lastSetNextBundleId, "manifest-b-id")
    }

    func testBackgroundDownloadRejectsRetainedErrorBundleListedAfterNewerSameVersionBundle() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let downloadEntered = OnceSignal()
        let allowFinish = OnceSignal()

        let current = BundleInfo(
            id: "current-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "cur"
        )
        let retainedError = BundleInfo(
            id: "failed-9.3.0",
            version: "9.3.0",
            status: .ERROR,
            downloaded: Date(),
            checksum: "abc123"
        )
        let jsBundle = BundleInfo(
            id: "js-9.3.0",
            version: "9.3.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: "abc123"
        )
        let latest = AppVersion()
        latest.version = "9.3.0"
        latest.url = "https://example.com/update-9.3.0.zip"
        latest.checksum = "abc123"

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.downloadedBundleValue = jsBundle
        // The retained ERROR copy is listed after the new JS copy, so a first-match lookup would miss it.
        updater.additionalVersionBundles = [retainedError]
        updater.onDownloadStart = { [weak updater] in
            updater?.existingBundleValue = jsBundle
            downloadEntered.signal()
            XCTAssertEqual(allowFinish.wait(timeout: .now() + 5.0), .success, "JS must remain in flight until rejection")
        }

        // Run the check on the test thread while the JS transfer is paused on its worker.
        // A second queued worker could start after the transfer's five-second gate expired.
        let testPlugin = InlineBackgroundCheckPlugin()
        testPlugin.logger = testLogger
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        let jsDone = expectation(description: "JS download succeeded")
        DispatchQueue.global(qos: .userInitiated).async {
            defer { jsDone.fulfill() }
            let downloaded = try? testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/update-9.3.0.zip",
                version: "9.3.0",
                sessionKey: "",
                checksum: "abc123",
                manifestEntries: nil
            )
            XCTAssertEqual(downloaded?.getId(), "js-9.3.0")
        }
        XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)
        XCTAssertEqual(updater.getBundleInfoByVersionName(version: "9.3.0")?.getId(), "js-9.3.0")

        testPlugin.backgroundDownload()
        XCTAssertEqual(testPlugin.readyMessages, ["Latest version is in error state. Aborting update."])
        XCTAssertEqual(updater.setNextBundleCalls, 0)
        XCTAssertEqual(updater.downloadCalls, 1)

        allowFinish.signal()
        wait(for: [jsDone], timeout: 5.0)
    }

    func testBackgroundDownloadDoesNotReuseManifestBundlePublishedBetweenInFlightCheckAndLookup() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let jsManifestPersisted = OnceSignal()
        let allowJsFinish = OnceSignal()
        let backgroundLookupStarted = OnceSignal()
        let waiterJoined = OnceSignal()
        let jsReachedSlotAcquire = OnceSignal()

        let current = BundleInfo(
            id: "current-id",
            version: "1.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "cur"
        )
        let manifestABundle = BundleInfo(
            id: "race-manifest-a",
            version: "9.4.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: ""
        )
        let manifestBBundle = BundleInfo(
            id: "race-manifest-b",
            version: "9.4.0",
            status: .PENDING,
            downloaded: Date(),
            checksum: ""
        )
        let manifestA = [
            ManifestEntry(file_name: "index.html", file_hash: "race-hash-a", download_url: "https://example.com/a/index.html")
        ]
        let manifestB = [
            ManifestEntry(file_name: "index.html", file_hash: "race-hash-b", download_url: "https://example.com/b/index.html")
        ]

        let latest = AppVersion()
        latest.version = "9.4.0"
        latest.url = "https://example.com/manifest-9.4.0"
        latest.manifest = manifestB

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.manifestBundlesByFirstHash = [
            "race-hash-a": manifestABundle,
            "race-hash-b": manifestBBundle
        ]
        updater.onManifestDownload = { manifest in
            guard manifest.first?.file_hash == "race-hash-a" else {
                return
            }
            // Simulate downloadManifest persisting PENDING A before its fingerprint is recorded.
            updater.existingBundleValue = manifestABundle
            jsManifestPersisted.signal()
            _ = allowJsFinish.wait(timeout: .now() + 5.0)
        }

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        testPlugin.onCoalesceWaiterJoinedForTesting = { _ in waiterJoined.signal() }
        // The background check is inside its lookup when this first fires, so the first caller is the JS worker.
        testPlugin.onDownloadSlotAcquireAttemptForTesting = { _ in jsReachedSlotAcquire.signal() }

        let jsDone = expectation(description: "JS manifest A finished")
        var jsAtSlotDuringLookup: DispatchTimeoutResult?
        var persistDuringLookup: DispatchTimeoutResult?
        // Start the JS download for manifest A exactly when the background check looks up the stored bundle,
        // i.e. after it decided whether a download is in flight, and give it time to persist A before the lookup
        // returns. With an atomic snapshot the JS download cannot claim its slot (and so cannot persist A) until the
        // lookup is done; without it, A is persisted here and was previously reused without a fingerprint check.
        updater.onVersionLookup = {
            guard backgroundLookupStarted.signal() else {
                return
            }
            DispatchQueue.global(qos: .userInitiated).async {
                defer { jsDone.fulfill() }
                _ = try? testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/manifest-9.4.0",
                    version: "9.4.0",
                    sessionKey: "",
                    checksum: "",
                    manifestEntries: manifestA
                )
            }
            // The JS worker must actually reach slot acquisition before the lookup returns.
            jsAtSlotDuringLookup = jsReachedSlotAcquire.wait(timeout: .now() + 5.0)
            persistDuringLookup = jsManifestPersisted.wait(timeout: .now() + 0.5)
        }

        let bgFinished = expectation(description: "background queued a bundle")
        updater.onSetNextBundle = {
            bgFinished.fulfill()
        }

        testPlugin.backgroundDownload()
        XCTAssertEqual(backgroundLookupStarted.wait(timeout: .now() + 5.0), .success)
        // Usually one download waits behind the other, but they may also serialize without overlapping
        // (the background check finishes B before JS takes the slot), so a waiter is not required.
        _ = waiterJoined.wait(timeout: .now() + 2.0)
        allowJsFinish.signal()
        wait(for: [bgFinished, jsDone], timeout: 5.0)

        // The JS worker was at the slot boundary, yet the lookup snapshot holds downloadLock, so JS manifest A
        // could not be published mid-lookup.
        XCTAssertEqual(jsAtSlotDuringLookup, .success)
        XCTAssertEqual(persistDuringLookup, .timedOut)
        XCTAssertEqual(jsManifestPersisted.wait(timeout: .now()), .success)

        XCTAssertEqual(updater.lastSetNextBundleId, "race-manifest-b")
        XCTAssertEqual(updater.manifestDownloadCalls, 2)
    }

    func testBackgroundDownloadDoesNotReuseCompletedZipForManifestRequest() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        let current = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "cur")
        let zipBundle = BundleInfo(id: "zip-9.5.0", version: "9.5.0", status: .PENDING, downloaded: Date(), checksum: "abc123")
        let manifestBundle = BundleInfo(id: "manifest-9.5.0", version: "9.5.0", status: .PENDING, downloaded: Date(), checksum: "")
        let manifestB = [
            ManifestEntry(file_name: "index.html", file_hash: "zip-vs-manifest-b", download_url: "https://example.com/b/index.html")
        ]
        let latest = AppVersion()
        latest.version = "9.5.0"
        latest.url = "https://example.com/manifest-9.5.0"
        latest.manifest = manifestB

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.downloadedBundleValue = zipBundle
        updater.manifestBundlesByFirstHash = ["zip-vs-manifest-b": manifestBundle]

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        // JS completes a ZIP download of the same version before the automatic check runs.
        let jsBundle = try testPlugin.downloadBundleForTesting(
            urlString: "https://example.com/update-9.5.0.zip",
            version: "9.5.0",
            sessionKey: "",
            checksum: "abc123",
            manifestEntries: nil
        )
        XCTAssertEqual(jsBundle.getId(), "zip-9.5.0")
        updater.existingBundleValue = zipBundle

        let bgFinished = expectation(description: "background downloaded the requested manifest")
        updater.onSetNextBundle = { bgFinished.fulfill() }
        testPlugin.backgroundDownload()
        wait(for: [bgFinished], timeout: 5.0)

        XCTAssertEqual(updater.manifestDownloadCalls, 1)
        XCTAssertEqual(updater.lastSetNextBundleId, "manifest-9.5.0")
    }

    func testBackgroundDownloadReusesMatchingManifestCopyListedAfterAnotherCompleteCopy() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        let current = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "cur")
        let manifestABundle = BundleInfo(id: "copies-manifest-a", version: "9.6.0", status: .PENDING, downloaded: Date(), checksum: "")
        let manifestBBundle = BundleInfo(id: "copies-manifest-b", version: "9.6.0", status: .PENDING, downloaded: Date(), checksum: "")
        let manifestA = [
            ManifestEntry(file_name: "index.html", file_hash: "copies-hash-a", download_url: "https://example.com/a/index.html")
        ]
        let manifestB = [
            ManifestEntry(file_name: "index.html", file_hash: "copies-hash-b", download_url: "https://example.com/b/index.html")
        ]
        let latest = AppVersion()
        latest.version = "9.6.0"
        latest.url = "https://example.com/manifest-9.6.0"
        latest.manifest = manifestB

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.manifestBundlesByFirstHash = [
            "copies-hash-a": manifestABundle,
            "copies-hash-b": manifestBBundle
        ]

        let testPlugin = InlineBackgroundCheckPlugin()
        testPlugin.logger = testLogger
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        for manifest in [manifestA, manifestB] {
            _ = try testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/manifest-9.6.0",
                version: "9.6.0",
                sessionKey: "",
                checksum: "",
                manifestEntries: manifest
            )
        }
        XCTAssertEqual(updater.manifestDownloadCalls, 2)
        // Manifest A is listed first; the requested manifest B is a later complete copy.
        updater.existingBundleValue = manifestABundle
        updater.additionalVersionBundles = [manifestBBundle]

        // Run the whole check before inspecting which copy was queued.
        var backgroundSlotAttempts = 0
        testPlugin.onDownloadSlotAcquireAttemptForTesting = { _ in
            backgroundSlotAttempts += 1
        }
        testPlugin.backgroundDownload()

        XCTAssertEqual(updater.manifestDownloadCalls, 2)
        XCTAssertEqual(updater.setNextBundleCalls, 1)
        XCTAssertEqual(updater.lastSetNextBundleId, "copies-manifest-b")
        XCTAssertEqual(backgroundSlotAttempts, 0, "Reusing the matching copy must not acquire a download slot")
    }

    func testBackgroundDownloadRejectsVersionMarkedErrorWhileWaitingOnSharedDownload() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let downloadEntered = OnceSignal()
        let allowFinish = OnceSignal()

        let current = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "cur")
        let jsBundle = BundleInfo(id: "wait-js-9.7.0", version: "9.7.0", status: .PENDING, downloaded: Date(), checksum: "abc123")
        let markedError = BundleInfo(id: "wait-error-9.7.0", version: "9.7.0", status: .ERROR, downloaded: Date(), checksum: "abc123")
        let latest = AppVersion()
        latest.version = "9.7.0"
        latest.url = "https://example.com/update-9.7.0.zip"
        latest.checksum = "abc123"

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.downloadedBundleValue = jsBundle
        updater.onDownloadStart = {
            downloadEntered.signal()
            XCTAssertEqual(allowFinish.wait(timeout: .now() + 5.0), .success, "The JS transfer must stay paused until the waiter joins")
        }

        let testPlugin = InlineBackgroundCheckPlugin()
        testPlugin.logger = testLogger
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        // The waiter has acquired the shared flight and released the download lock.
        // Mark the other copy before the owner can finish, without scheduling a third worker.
        var joinedVersions: [String] = []
        testPlugin.onCoalesceWaiterJoinedForTesting = { version in
            joinedVersions.append(version)
            updater.additionalVersionBundles = [markedError]
            updater.existingBundleValue = jsBundle
            allowFinish.signal()
        }

        let jsDone = expectation(description: "JS download finished")
        DispatchQueue.global(qos: .userInitiated).async {
            defer { jsDone.fulfill() }
            let downloaded = try? testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/update-9.7.0.zip",
                version: "9.7.0",
                sessionKey: "",
                checksum: "abc123",
                manifestEntries: nil
            )
            XCTAssertEqual(downloaded?.getId(), jsBundle.getId())
        }
        XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)

        testPlugin.backgroundDownload()
        allowFinish.signal() // Release the owner even if the check unexpectedly skipped the shared flight.
        wait(for: [jsDone], timeout: 5.0)
        XCTAssertEqual(joinedVersions, ["9.7.0"])
        XCTAssertEqual(testPlugin.readyMessages, ["Latest version is in error state. Aborting update."])
        XCTAssertEqual(updater.setNextBundleCalls, 0)
        XCTAssertEqual(updater.downloadCalls, 1)
    }

    func testBackgroundDownloadFillsServerMetadataWhenSlotOwnerReusesStoredBundle() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        let current = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "cur")
        let jsBundle = BundleInfo(id: "reuse-js-9.8.0", version: "9.8.0", status: .PENDING, downloaded: Date(), checksum: "abc123")
        let latest = AppVersion()
        latest.version = "9.8.0"
        latest.url = "https://example.com/update-9.8.0.zip"
        latest.checksum = "abc123"
        latest.link = "https://example.com/release-notes"
        latest.comment = "server comment"

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.downloadedBundleValue = jsBundle
        updater.onDownloadStart = {
            updater.existingBundleValue = jsBundle
        }

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        // JS completes its download after the background snapshot but before the background check takes the slot.
        let jsRan = OnceSignal()
        testPlugin.onDownloadSlotAcquireAttemptForTesting = { _ in
            guard jsRan.signal() else {
                return
            }
            _ = try? testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/update-9.8.0.zip",
                version: "9.8.0",
                sessionKey: "",
                checksum: "abc123",
                manifestEntries: nil
            )
        }

        let metadataNotified = expectation(description: "updateAvailable emitted for the reused bundle")
        var notifiedBundle: [String: Any]?
        testPlugin.onUpdateAvailable = { bundle in
            guard bundle["id"] as? String == "reuse-js-9.8.0" else {
                return
            }
            notifiedBundle = bundle
            metadataNotified.fulfill()
        }
        testPlugin.backgroundDownload()
        wait(for: [metadataNotified], timeout: 5.0)

        // Only the JS download hit the network; the slot owner reused its bundle by checksum.
        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(updater.lastSetNextBundleId, "reuse-js-9.8.0")
        XCTAssertEqual(notifiedBundle?["link"] as? String, "https://example.com/release-notes")
        XCTAssertEqual(notifiedBundle?["comment"] as? String, "server comment")
    }

    func testBackgroundDownloadDoesNotQueueBundleMarkedErrorBeforeCommit() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        let current = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "cur")
        let downloaded = BundleInfo(id: "commit-9.9.0", version: "9.9.0", status: .PENDING, downloaded: Date(), checksum: "abc123")
        let latest = AppVersion()
        latest.version = "9.9.0"
        latest.url = "https://example.com/update-9.9.0.zip"
        latest.checksum = "abc123"

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.downloadedBundleValue = downloaded
        updater.onDownloadStart = {
            // setBundleError marks the bundle after the automatic check scanned the version for ERROR copies.
            updater.storedBundleInfoOverrides["commit-9.9.0"] = BundleInfo(
                id: "commit-9.9.0",
                version: "9.9.0",
                status: .ERROR,
                downloaded: Date(),
                checksum: "abc123"
            )
        }

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        let bgRejected = expectation(description: "commit rejected the bundle marked ERROR")
        testPlugin.onSendReadyToJs = { msg in
            if msg == "Latest version is in error state. Aborting update." {
                bgRejected.fulfill()
            }
        }
        testPlugin.backgroundDownload()
        wait(for: [bgRejected], timeout: 5.0)

        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(updater.setNextBundleCalls, 0)
    }

    func testFillStoredBundleMetadataDoesNotRecreateDeletedRecord() {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        let id = "deletedMeta"
        UserDefaults.standard.removeObject(forKey: "\(id)_info")

        let filled = updater.fillStoredBundleMetadataIfPresent(id: id, link: "https://example.com", comment: "c")

        XCTAssertNil(filled)
        XCTAssertNil(UserDefaults.standard.object(forKey: "\(id)_info"))
    }

    func testApplyCurrentBundleToBridgeReloadsAtomicallyOnMainThread() throws {
        let serverURL = try XCTUnwrap(URL(string: "capacitor://localhost"))
        let targetPath = "/var/mobile/Containers/Data/Application/bundle-2.0.0"
        var activeBasePath = "/var/mobile/Containers/Data/Application/public"
        var events: [String] = []
        var loadedURL: URL?
        var basePathAtLoadTime: String?

        CapacitorUpdaterPlugin.reloadServerBasePathAtomically(
            path: targetPath,
            serverURL: serverURL,
            setServerBasePath: { nextPath in
                activeBasePath = nextPath
                events.append("setServerBasePath")
            },
            loadRequest: { request in
                loadedURL = request.url
                basePathAtLoadTime = activeBasePath
                events.append("load")
            }
        )

        XCTAssertEqual(events, ["setServerBasePath", "load"])
        XCTAssertEqual(loadedURL, serverURL)
        XCTAssertEqual(basePathAtLoadTime, targetPath)
    }

    #if CAPGO_UPDATER_PREVIEW
    private func prepareActiveStartupPreview(version: String) -> HealthStatsCapgoUpdater {
        let defaults = UserDefaults.standard
        for key in ["LatestNativeBuildVersion", plugin.previewSessionDefaultsKey, plugin.previewPreviousAppIdDefaultsKey] {
            let previous = defaults.object(forKey: key)
            addTeardownBlock { defaults.set(previous, forKey: key) }
        }
        defaults.set("2.0.0", forKey: "LatestNativeBuildVersion")
        defaults.set(true, forKey: plugin.previewSessionDefaultsKey)
        defaults.set("live.app", forKey: plugin.previewPreviousAppIdDefaultsKey)
        let updater = ResettingHealthStatsCapgoUpdater()
        plugin.logger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        updater.setLogger(plugin.logger)
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        updater.currentBundleValue = makeOnlyDownloadBundle(id: "preview", version: version, status: .SUCCESS)
        updater.appId = "preview.app"
        updater.statsUrl = "https://example.com/stats"
        updater.previewSession = true
        plugin.implementation = updater
        plugin.previewSessionEnabled = true
        XCTAssertFalse(updater.canQueueStats())
        return updater
    }

    func testStartupFlushReportsRejectedActivePreviewOnceForLiveApp() {
        let updater = prepareActiveStartupPreview(version: "1.9.9")
        XCTAssertTrue(plugin.resetStartupBundleAndReportAppLaunchStartForTesting(
            resetWhenUpdate: false, nativeBuildVersionChanged: false
        ))
        XCTAssertFalse(plugin.previewSessionEnabled)
        XCTAssertTrue(updater.canQueueStats())
        XCTAssertEqual(updater.statCount("version_below_native"), 1)
        XCTAssertEqual(updater.sentStatsAppIdOverrides.last ?? nil, "live.app")
        updater.flushPendingVersionBelowNativeStat()
        XCTAssertEqual(updater.statCount("version_below_native"), 1)
    }

    func testStartupFlushDoesNotReportCompatibleActivePreview() {
        let updater = prepareActiveStartupPreview(version: "2.0.0")
        XCTAssertFalse(plugin.resetStartupBundleAndReportAppLaunchStartForTesting(
            resetWhenUpdate: false, nativeBuildVersionChanged: false
        ))
        XCTAssertTrue(plugin.previewSessionEnabled)
        XCTAssertTrue(updater.previewSession)
        XCTAssertEqual(updater.statCount("version_below_native"), 0)
        // Make a spurious pending rejection observable even though preview suppressed the launch flush.
        updater.previewSession = false
        updater.flushPendingVersionBelowNativeStat()
        XCTAssertEqual(updater.statCount("version_below_native"), 0)
    }

    func testStartupFlushOmitsRejectedPreviewVersion() {
        for buildChanged in [false, true] {
            let updater = prepareActiveStartupPreview(version: "1.9.9")
            XCTAssertTrue(plugin.resetStartupBundleAndReportAppLaunchStartForTesting(
                resetWhenUpdate: false, nativeBuildVersionChanged: buildChanged
            ))
            XCTAssertFalse(plugin.previewSessionEnabled)
            updater.flushPendingVersionBelowNativeStat()
            XCTAssertEqual(updater.rejectedVersions, [""])
            XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
            XCTAssertEqual(updater.rejectedVersions, ["", "1.9.9"])
        }
    }
    #endif

    func testErrorAndQueuedNoNeedUpdateCompletionsAreLiveOnly() {
        let (plugin, updater) = makeAtBackgroundPlugin(existing: makeOnlyDownloadBundle())
        plugin.setPeriodCheckDelayForTesting(0)
        plugin.endBackGroundTaskWithNotifForTesting(
            msg: "check failed", latestVersionName: "1.0.0", current: updater.getCurrentBundle(), error: true
        )
        plugin.backgroundDownload()

        XCTAssertEqual(updater.setNextBundleCalls, 1)
        let named = plugin.notifiedEvents.filter { $0.name == "noNeedUpdate" }
        let forwarded = plugin.notifiedEvents.filter {
            $0.name == CapacitorUpdaterPlugin.updaterEvent && $0.data?["type"] as? String == "noNeedUpdate"
        }
        XCTAssertEqual(named.map { $0.retain }, [false, false])
        XCTAssertEqual(forwarded.map { $0.retain }, [false, false])
    }

    func testManualNextClearsReplayEvenWhenSelectionIsConsumedImmediately() throws {
        let plugin = ManualNextInterleavingPlugin()
        let updater = FreshDownloadCapgoUpdater()
        let bundle = makeOnlyDownloadBundle()
        updater.downloadedBundleValue = bundle
        plugin.implementation = updater
        plugin.retainedEventArguments = NSMutableDictionary()
        plugin.setPeriodCheckDelayForTesting(0)
        plugin.notifyListenersOnMainForTesting("noNeedUpdate", data: ["bundle": [:]], retainUntilConsumed: true)
        plugin.afterSelection = { _ in
            XCTAssertEqual(updater.getNextBundle()?.getId(), bundle.getId())
            _ = updater.setNextBundle(next: nil)
        }
        var resolved = false
        plugin.next(try XCTUnwrap(makeNextCall(id: bundle.getId()) { resolved = true }))
        XCTAssertTrue(resolved)
        XCTAssertNil(plugin.retainedEventArguments?["noNeedUpdate"])
        XCTAssertFalse(plugin.retainedUpdaterEventPayloadTypesForTesting().contains("noNeedUpdate"))
    }

    func testShakeSelectionClearsNoNeedUpdateReplayOnlyOnSuccess() {
        let plugin = CapacitorUpdaterPlugin()
        let updater = FreshDownloadCapgoUpdater()
        let bundle = makeOnlyDownloadBundle()
        updater.downloadedBundleValue = bundle
        plugin.implementation = updater
        plugin.retainedEventArguments = NSMutableDictionary()
        plugin.setPeriodCheckDelayForTesting(0)
        plugin.notifyListenersOnMainForTesting("appReady", data: ["status": "ok"], retainUntilConsumed: true)
        plugin.notifyListenersOnMainForTesting("noNeedUpdate", data: ["bundle": [:]], retainUntilConsumed: true)
        for succeeds in [false, true] {
            updater.setNextBundleSucceeds = succeeds
            XCTAssertEqual(plugin.queueSelectedBundle(id: bundle.getId()) != nil, succeeds)
            XCTAssertEqual(plugin.retainedEventArguments?["noNeedUpdate"] == nil, succeeds)
            XCTAssertEqual(plugin.retainedUpdaterEventPayloadTypesForTesting(), succeeds ? ["appReady"] : ["appReady", "noNeedUpdate"])
        }
    }

    func testInFlightCheckDoesNotRetainNoNeedUpdateAfterManualNext() throws {
        let bundle = makeOnlyDownloadBundle()
        let (plugin, updater) = makeAtBackgroundPlugin(downloaded: bundle)
        plugin.setPeriodCheckDelayForTesting(0)
        updater.latestResponse.version = updater.getCurrentBundle().getVersionName()
        var resolved = false
        let call = try XCTUnwrap(makeNextCall(id: bundle.getId()) { resolved = true })
        updater.onGetLatest = { [weak plugin] in plugin?.next(call) }

        plugin.backgroundDownload()

        XCTAssertTrue(resolved)
        XCTAssertEqual(updater.getNextBundle()?.getId(), bundle.getId())
        XCTAssertEqual(plugin.notifiedEventRetainValues["noNeedUpdate"], false)
        XCTAssertFalse(plugin.retainedUpdaterEventPayloadTypesForTesting().contains("noNeedUpdate"))
    }

}

private final class OnceSignal {
    private static let pollInterval: TimeInterval = 0.001
    private let lock = NSLock()
    private var signaled = false

    private var isSignaled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return signaled
    }

    @discardableResult
    func signal() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let changed = !signaled
        signaled = true
        return changed
    }

    func wait(timeout: DispatchTime) -> DispatchTimeoutResult {
        while !isSignaled {
            if DispatchTime.now() >= timeout {
                return isSignaled ? .success : .timedOut
            }
            Thread.sleep(forTimeInterval: Self.pollInterval)
        }
        return .success
    }
}

private final class CoalescingDownloadCapgoUpdater: FreshDownloadCapgoUpdater {
    private let stateLock = NSLock()
    var onSetNextBundle: (() -> Void)?
    var onManifestDownloadStart: (() -> Void)?
    var downloadedManifestBundleValue: BundleInfo?
    var manifestDownloadBundles: [BundleInfo] = []
    /// When set, manifest downloads return the bundle keyed by the first entry's file hash instead of call order.
    var manifestBundlesByFirstHash: [String: BundleInfo] = [:]
    var onManifestDownload: (([ManifestEntry]) -> Void)?
    var onVersionValidated: (() -> Void)?
    var onVersionLookup: (() -> Void)?
    var zipDownloadBundles: [BundleInfo?] = []
    private var transferEvents: [String] = []

    var zipTransferEvents: [String] {
        stateLock.lock()
        defer { stateLock.unlock() }
        return transferEvents
    }

    private var manifestCallCount = 0

    var manifestDownloadCalls: Int {
        stateLock.lock()
        defer { stateLock.unlock() }
        return manifestCallCount
    }

    override var currentBundleValue: BundleInfo! {
        get {
            stateLock.lock()
            defer { stateLock.unlock() }
            return super.currentBundleValue
        }
        set {
            stateLock.lock()
            super.currentBundleValue = newValue
            stateLock.unlock()
        }
    }

    override var existingBundleValue: BundleInfo? {
        get {
            stateLock.lock()
            defer { stateLock.unlock() }
            return super.existingBundleValue
        }
        set {
            stateLock.lock()
            super.existingBundleValue = newValue
            stateLock.unlock()
        }
    }

    override func downloadVerifiedWithTransferHook(
        url: URL,
        version: String,
        sessionKey: String,
        expectedChecksum: String,
        link: String?,
        comment: String?,
        beforeTransfer: (() throws -> Void)?
    ) throws -> BundleInfo {
        try beforeTransfer?()
        return try self.downloadVerified(
            url: url,
            version: version,
            sessionKey: sessionKey,
            expectedChecksum: expectedChecksum,
            link: link,
            comment: comment
        )
    }

    override func downloadManifestWithTransferHook(
        manifest: [ManifestEntry],
        version: String,
        sessionKey: String,
        link: String?,
        comment: String?,
        beforeTransfer: (() throws -> Void)?
    ) throws -> BundleInfo {
        try beforeTransfer?()
        return try self.downloadManifest(
            manifest: manifest,
            version: version,
            sessionKey: sessionKey,
            link: link,
            comment: comment
        )
    }

    override func downloadVerified(
        url _: URL,
        version _: String,
        sessionKey _: String,
        expectedChecksum _: String,
        link _: String? = nil,
        comment _: String? = nil
    ) throws -> BundleInfo {
        stateLock.lock()
        let index = downloadCalls
        downloadCalls += 1
        transferEvents.append("start \(index)")
        let bundle: BundleInfo? = index < zipDownloadBundles.count
            ? zipDownloadBundles[index]
            : downloadedBundleValue
        stateLock.unlock()

        defer {
            stateLock.lock()
            transferEvents.append("finish \(index)")
            stateLock.unlock()
        }
        onDownloadStart?()
        if let bundle {
            return bundle
        }
        throw NSError(domain: "CapacitorUpdaterPluginTests", code: 1)
    }

    override func requireVersionNotBelowBuiltin(
        _ version: String,
        deferVersionBelowNativeStat: Bool = false,
        deferredStatAppId: String? = nil,
        redactStatVersion: Bool = false
    ) throws {
        try super.requireVersionNotBelowBuiltin(
            version,
            deferVersionBelowNativeStat: deferVersionBelowNativeStat,
            deferredStatAppId: deferredStatAppId,
            redactStatVersion: redactStatVersion
        )
        onVersionValidated?()
    }

    override func getBundleInfosByVersionName(version: String) -> [BundleInfo] {
        onVersionLookup?()
        return super.getBundleInfosByVersionName(version: version)
    }

    override func downloadManifest(
        manifest: [ManifestEntry],
        version _: String,
        sessionKey _: String,
        link _: String? = nil,
        comment _: String? = nil
    ) throws -> BundleInfo {
        stateLock.lock()
        manifestCallCount += 1
        let index = manifestCallCount - 1
        let bundle: BundleInfo?
        if let hash = manifest.first?.file_hash, let mapped = manifestBundlesByFirstHash[hash] {
            bundle = mapped
        } else {
            bundle = index < manifestDownloadBundles.count
                ? manifestDownloadBundles[index]
                : downloadedManifestBundleValue
        }
        stateLock.unlock()

        onManifestDownloadStart?()
        onManifestDownload?(manifest)
        if let bundle {
            return bundle
        }
        throw NSError(domain: "CapacitorUpdaterPluginTests", code: 2)
    }

    override func setNextBundle(next: String?) -> Bool {
        let result = super.setNextBundle(next: next)
        onSetNextBundle?()
        return result
    }
}

private final class InlineBackgroundCheckPlugin: TestableCapacitorUpdaterPlugin {
    private(set) var readyMessages: [String] = []

    override func beginDownloadBackgroundTask(forCheckGeneration generation: UInt64) {
        // The test runs the check inline without registering a UIKit background task.
    }

    override func sendReadyToJs(current: BundleInfo, msg: String) {
        readyMessages.append(msg)
    }
}

private final class ConcurrentDownloadCapacitorUpdaterPlugin: CapacitorUpdaterPlugin {
    var onSendReadyToJs: ((String) -> Void)?
    var onUpdateAvailable: (([String: Any]) -> Void)?
    private let eventsLock = NSLock()
    private var updateAvailableBundles: [[String: Any]] = []

    var notifiedUpdateAvailableBundles: [[String: Any]] {
        eventsLock.lock()
        defer { eventsLock.unlock() }
        return updateAvailableBundles
    }

    override func beginDownloadBackgroundTask(forCheckGeneration generation: UInt64) {}
    override func endBackGroundTask(forCheckGeneration generation: UInt64? = nil) {}
    override func notifyListeners(_ eventName: String, data: [String: Any]?, retainUntilConsumed retain: Bool) {
        guard eventName == "updateAvailable", let bundle = data?["bundle"] as? [String: Any] else {
            return
        }
        eventsLock.lock()
        updateAvailableBundles.append(bundle)
        eventsLock.unlock()
        onUpdateAvailable?(bundle)
    }
    override func sendReadyToJs(current: BundleInfo, msg: String) {
        onSendReadyToJs?(msg)
    }
}
