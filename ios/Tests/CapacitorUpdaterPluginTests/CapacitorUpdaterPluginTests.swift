import XCTest
import WebKit
@testable import CapacitorUpdaterPlugin
import Capacitor

/// Since 9.0.0 the plugin emits every event as `updaterEvent` with `{ type, data }`. Test doubles
/// record the inner type and payload so assertions keep naming the event (`download`, `appReady`, ...).
func decodeUpdaterEvent(_ eventName: String, data: [String: Any]?) -> (name: String, data: [String: Any]?) {
    guard eventName == CapacitorUpdaterPlugin.updaterEvent, let type = data?["type"] as? String else {
        return (eventName, data)
    }
    return (type, data?["data"] as? [String: Any])
}

private let channelSelfTestURLString = "https://example.com/channel"

private func channelSelfTestURL() throws -> URL {
    try XCTUnwrap(URL(string: channelSelfTestURLString))
}

private func persistDefaultChannelTestUpdater(defaultChannel: String) -> ChannelRequestCapgoUpdater {
    let updater = ChannelRequestCapgoUpdater()
    updater.setLogger(Logger.quietForTests())
    updater.defaultChannel = defaultChannel
    return updater
}

private class TestableCapacitorUpdaterPlugin: CapacitorUpdaterPlugin {
    override init() {
        super.init()
        useQuietTestLogger()
    }

    private(set) var notifiedEventNames: [String] = []
    private(set) var notifiedEventPayloads: [String: [String: Any]] = [:]
    private(set) var notifiedEventRetainValues: [String: Bool] = [:]
    /// Raw bridge calls, before decoding the `updaterEvent` envelope.
    private(set) var notifiedEvents: [(name: String, data: [String: Any]?, retain: Bool)] = []
    private(set) var emittedWindowEvents: [(name: String, data: String)] = []

    override func emitWindowJSEvent(eventName: String, data: String) {
        emittedWindowEvents.append((name: eventName, data: data))
    }

    /// Records the decoded updaterEvent type and payload; `notifiedEvents` keeps the raw bridge call.
    override func notifyListeners(_ eventName: String, data: [String: Any]?, retainUntilConsumed retain: Bool) {
        notifiedEvents.append((name: eventName, data: data, retain: retain))
        let event = decodeUpdaterEvent(eventName, data: data)
        notifiedEventNames.append(event.name)
        notifiedEventRetainValues[event.name] = retain
        if let payload = event.data {
            notifiedEventPayloads[event.name] = payload
        }
    }

    override func endBackGroundTask() {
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

private final class ManifestReusePlugin: TestableCapacitorUpdaterPlugin {
    private(set) var readyCount = 0

    override func beginDownloadBackgroundTask() {
        // The test controls the download lifecycle without requesting background time from UIKit.
    }

    override func sendReadyToJs(current _: BundleInfo, msg _: String) {
        readyCount += 1
    }
}

private final class RealSendReadyCapacitorUpdaterPlugin: CapacitorUpdaterPlugin {
    override init() {
        super.init()
        useQuietTestLogger()
    }

    private let eventLock = NSLock()
    private var _notifiedEventNames: [String] = []
    private var _notifiedEventPayloads: [String: [String: Any]] = [:]
    private var _appReadyNotifiedAt: Date?
    private var _appReadyNotifiedOnMainThread: Bool?
    private var _appReadyRetainUntilConsumed: Bool?
    private var recordedAppReadyRawEventName: String?

    /// The bridge event name the appReady notification went out under (v9: `updaterEvent`).
    var appReadyRawEventName: String? {
        eventLock.lock()
        defer { eventLock.unlock() }
        return recordedAppReadyRawEventName
    }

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

    /// Records the decoded updaterEvent type and payload; `notifiedEvents` keeps the raw bridge call.
    override func notifyListeners(_ eventName: String, data: [String: Any]?, retainUntilConsumed retain: Bool) {
        let event = decodeUpdaterEvent(eventName, data: data)
        eventLock.lock()
        _notifiedEventNames.append(event.name)
        if event.name == "appReady" {
            _appReadyNotifiedAt = Date()
            _appReadyNotifiedOnMainThread = Thread.isMainThread
            _appReadyRetainUntilConsumed = retain
            recordedAppReadyRawEventName = eventName
        }
        if let payload = event.data {
            _notifiedEventPayloads[event.name] = payload
        }
        eventLock.unlock()
    }

    override func endBackGroundTask() {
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
    var setNextBundleSucceeds = true
    var sentStatsActions: [String] = []

    override func getLatest(url: URL, channel: String?, appIdOverride: String? = nil) -> AppVersion {
        onGetLatest?()
        return latestResponse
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
        return currentBundleValue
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

    override func setNextBundle(next: String?) -> Bool {
        setNextBundleCalls += 1
        lastSetNextBundleId = next
        return setNextBundleSucceeds
    }

    override func sendStats(action: String, versionName: String? = nil, oldVersionName: String? = "") {
        sentStatsActions.append(action)
    }

    override func sendStats(action: String, versionName: String?, oldVersionName: String?, metadata: [String: String]) {
        sentStatsActions.append(action)
        lastStatsVersionName = versionName
        lastStatsMetadata = metadata
    }
}

private final class SplashTimeoutCapgoUpdater: FreshDownloadCapgoUpdater {
    var stagePendingReloadCalls = 0
    private var queuedBundle: BundleInfo?

    override func downloadManifestWithTransferHook(
        manifest _: [ManifestEntry], version _: String, sessionKey _: String, link _: String?, comment _: String?,
        beforeTransfer: (() throws -> Void)?
    ) throws -> BundleInfo {
        try beforeTransfer?()
        downloadCalls += 1
        onDownloadStart?()
        return try XCTUnwrap(downloadedBundleValue)
    }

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

private final class SplashTimeoutCapacitorUpdaterPlugin: TestableCapacitorUpdaterPlugin {
    var reloadCalls = 0
    var resetCalls = 0

    override func beginDownloadBackgroundTask() {
        // The test controls the download lifecycle without requesting background time from UIKit.
    }
    override func checkAppReady() {}

    var onReload: (() -> Void)?
    /// Result of the n-th `reloadCurrentBundle()` call (1-based); nil means success.
    var reloadResult: ((Int) -> Bool)?

    override func reloadCurrentBundle() -> Bool {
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
    var lastStatsVersionName: String?
    var lastStatsOldVersionName: String?
    var lastStatsMetadata: [String: String]?
    var acknowledgeStats = true

    override func getCurrentBundle() -> BundleInfo {
        currentBundleValue
    }

    override func sendStats(action: String, versionName: String? = nil, oldVersionName: String? = "") {
        sentStatsActions.append(action)
        sentStatsMetadata.append(nil)
        lastStatsVersionName = versionName
        lastStatsOldVersionName = oldVersionName
        lastStatsMetadata = nil
    }

    override func sendStats(action: String, versionName: String?, oldVersionName: String?, metadata: [String: String]) {
        sentStatsActions.append(action)
        sentStatsMetadata.append(metadata)
        lastStatsVersionName = versionName
        lastStatsOldVersionName = oldVersionName
        lastStatsMetadata = metadata
    }

    override func sendStats(action: String, versionName: String?, oldVersionName: String?, metadata: [String: String], onSent: @escaping () -> Void) {
        sendStats(action: action, versionName: versionName, oldVersionName: oldVersionName, metadata: metadata)
        if acknowledgeStats {
            onSent()
        }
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
        true
    }

    override func stagePendingReload(bundle: BundleInfo) -> Bool {
        stagePendingReloadCalls += 1
        return stagePendingReloadResult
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

private final class ResetTestableCapacitorUpdaterPlugin: TestableCapacitorUpdaterPlugin {
    override func canPerformResetTransition() -> Bool {
        true
    }

    override func reloadCurrentBundle() -> Bool {
        true
    }

    override func reloadWithoutWaitingForAppReady() -> Bool {
        true
    }
}

private final class ReloadBypassCapacitorUpdaterPlugin: TestableCapacitorUpdaterPlugin {
    override func reloadCurrentBundle() -> Bool {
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

    override func reloadCurrentBundle() -> Bool {
        false
    }

    override func reloadWithoutWaitingForAppReady() -> Bool {
        false
    }

    override func restoreLiveBundleStateAfterFailedReload() {
        restoreLiveBundleStateAfterFailedReloadCalls += 1
    }
}

private final class SequenceReloadCapacitorUpdaterPlugin: TestableCapacitorUpdaterPlugin {
    var reloadResults = [false]
    private var reloadCallCount = 0
    var restoreLiveBundleStateAfterFailedReloadCalls = 0

    override func canPerformResetTransition() -> Bool {
        true
    }

    override func reloadCurrentBundle() -> Bool {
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

    override func sendStats(action: String, versionName: String? = nil, oldVersionName: String? = "") {
        lastStatsAction = action
        lastStatsVersionName = versionName
        lastStatsOldVersionName = oldVersionName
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

    /// Clearing a session-only ID must also remove an ID saved before persistence was disabled.
    func testSetCustomIdClearsStoredValueRegardlessOfPersistence() throws {
        let defaults = UserDefaults.standard
        let key = "CapacitorUpdater.customId"
        let previousValue = defaults.object(forKey: key)
        defer {
            defaults.set(previousValue, forKey: key)
            defaults.synchronize()
        }
        for persistAfterSaving in [false, true] {
            let testPlugin = CapacitorUpdaterPlugin()
            // The plugin's own updater persists its stats queue on shutdown (deinit): keep it off the real
            // capgo_pending_stats.json. The teardown block removes the directory after every plugin is gone.
            let statsDirectory = FileManager.default.temporaryDirectory
                .appendingPathComponent("CustomIdTests-\(UUID().uuidString)", isDirectory: true)
            testPlugin.implementation.pendingStatsDirectoryOverride = statsDirectory
            addTeardownBlock {
                try? FileManager.default.removeItem(at: statsDirectory)
            }
            var resolved = 0
            for customId in ["alice", "bob", ""] {
                if customId != "alice" {
                    testPlugin.persistCustomId = persistAfterSaving
                }
                let call = try XCTUnwrap(CAPPluginCall(
                    callbackId: "custom-id-test",
                    options: ["customId": customId],
                    success: { _, _ in resolved += 1 },
                    error: { _ in XCTFail("setCustomId should resolve") }
                ))
                testPlugin.setCustomId(call)
                XCTAssertEqual(testPlugin.implementation.customId, customId)
                if customId.isEmpty {
                    testPlugin.persistCustomId = true
                    XCTAssertNil(defaults.string(forKey: key))
                } else {
                    let expected = persistAfterSaving || customId == "alice" ? customId : "alice"
                    XCTAssertEqual(defaults.string(forKey: key), expected)
                }
            }
            XCTAssertEqual(resolved, 3)
        }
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
        CryptoCipher.setLogger(Logger.quietForTests())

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
        CryptoCipher.setLogger(Logger.quietForTests())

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
        let logger = Logger.quietForTests()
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
        updater.setLogger(Logger.quietForTests())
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
        updater.setLogger(Logger.quietForTests())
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
        updater.setLogger(Logger.quietForTests())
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
        updater.setLogger(Logger.quietForTests())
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
        updater.setLogger(Logger.quietForTests())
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
        updater.setLogger(Logger.quietForTests())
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
        XCTAssertFalse(resetImplementation.resetCalled)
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
        resetImplementation.setResult = false

        resetPlugin.implementation = resetImplementation

        XCTAssertFalse(resetPlugin._reset(toLastSuccessful: false, usePendingBundle: true))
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
        XCTAssertEqual(resetImplementation.setCalls, 1)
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

    func testResetToLastSuccessfulBelowNativeFloorFallsBackToBuiltin() {
        let resetPlugin = ResetTestableCapacitorUpdaterPlugin()
        let resetImplementation = ResetTrackingCapgoUpdater()
        // A native upgrade to 2.0.0 left a 1.5.0 last successful bundle behind.
        resetImplementation.versionBuild = "2.0.0"
        resetImplementation.fallbackBundleValue = BundleInfo(
            id: "fallback-id",
            version: "1.5.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "fallback"
        )
        // Both the replaced default updater and the test updater write pending stats; keep them out of the real file.
        let statsDirectory = FileManager.default.temporaryDirectory
            .appendingPathComponent("ResetFloorTests-\(UUID().uuidString)", isDirectory: true)
        resetPlugin.implementation.pendingStatsDirectoryOverride = statsDirectory
        resetImplementation.pendingStatsDirectoryOverride = statsDirectory
        addTeardownBlock {
            try? FileManager.default.removeItem(at: statsDirectory)
        }

        resetPlugin.implementation = resetImplementation

        XCTAssertTrue(resetPlugin._reset(toLastSuccessful: true, usePendingBundle: false))
        XCTAssertEqual(resetImplementation.setCalls, 0)
        XCTAssertTrue(resetImplementation.prepareResetStateForTransitionCalled)
        XCTAssertTrue(resetImplementation.finalizeResetTransitionCalled)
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
        // Retained like updateAvailable and appReady, so a listener attached after the check still sees it.
        XCTAssertEqual(testPlugin.notifiedEventRetainValues["noNeedUpdate"], true)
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
        XCTAssertFalse(testPlugin.notifiedEventNames.contains("majorAvailable"))
        XCTAssertEqual(testPlugin.notifiedEventPayloads["breakingAvailable"]?["version"] as? String, "2.0.0")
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
        XCTAssertFalse(testPlugin.notifiedEventNames.contains("majorAvailable"))
        XCTAssertEqual(testPlugin.notifiedEventPayloads["breakingAvailable"]?["version"] as? String, "1.0.0")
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
        XCTAssertFalse(testPlugin.notifiedEventNames.contains("majorAvailable"))
        XCTAssertEqual(testPlugin.notifiedEventPayloads["breakingAvailable"]?["version"] as? String, "2.0.0")
        XCTAssertFalse(testPlugin.notifiedEventNames.contains("downloadFailed"))
        XCTAssertFalse(blockedImplementation.sentStatsActions.contains("download_fail"))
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
        XCTAssertFalse(testPlugin.notifiedEventNames.contains("majorAvailable"))
        XCTAssertEqual(testPlugin.notifiedEventPayloads["breakingAvailable"]?["version"] as? String, "2.0.0")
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
    }

    func testEveryEventIsDeliveredOnlyAsUpdaterEvent() {
        let testPlugin = TestableCapacitorUpdaterPlugin()
        testPlugin.notifyListenersOnMainForTesting("download", data: ["percent": 10], retainUntilConsumed: false)
        testPlugin.notifyListenersOnMainForTesting("appReady", data: ["status": "ok"], retainUntilConsumed: true)

        // Per-event listeners were removed in 9.0.0: one bridge call per event, always as updaterEvent.
        XCTAssertEqual(testPlugin.notifiedEvents.map { $0.name }, ["updaterEvent", "updaterEvent"])
        let events = testPlugin.notifiedEvents
        guard events.count == 2 else {
            XCTFail("Expected exactly two bridge events, got \(events.count)")
            return
        }
        XCTAssertEqual(events[0].data?["type"] as? String, "download")
        XCTAssertEqual((events[0].data?["data"] as? [String: Any])?["percent"] as? Int, 10)
        XCTAssertFalse(events[0].retain)
        XCTAssertEqual(events[1].data?["type"] as? String, "appReady")
        XCTAssertEqual((events[1].data?["data"] as? [String: Any])?["status"] as? String, "ok")
        XCTAssertTrue(events[1].retain)
    }

    func testUpdaterEventPayloadHelpers() {
        let payload = CapacitorUpdaterPlugin.updaterEventPayload(eventName: "appReloaded", data: nil)
        XCTAssertEqual(payload["type"] as? String, "appReloaded")
        XCTAssertTrue((payload["data"] as? [String: Any])?.isEmpty ?? false)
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

    private func makeSplashTimeoutPlugin(
        mode: String = "onLaunch", timeoutMs: Int = 5000
    ) throws -> (SplashTimeoutCapacitorUpdaterPlugin, SplashTimeoutCapgoUpdater) {
        clearDelayStorage()
        CryptoCipher.setLogger(Logger.quietForTests())
        let implementation = SplashTimeoutCapgoUpdater()
        implementation.currentBundleValue = makeOnlyDownloadBundle(id: "current-id", version: "1.0.0", status: .SUCCESS)
        implementation.latestResponse = makeOnlyDownloadLatest()
        implementation.downloadedBundleValue = makeOnlyDownloadBundle()
        let testPlugin = SplashTimeoutCapacitorUpdaterPlugin()
        // Both the replaced default updater and the test updater write pending stats; keep them out of the real file.
        let statsDirectory = FileManager.default.temporaryDirectory
            .appendingPathComponent("SplashTimeoutTests-\(UUID().uuidString)", isDirectory: true)
        testPlugin.implementation.pendingStatsDirectoryOverride = statsDirectory
        implementation.pendingStatsDirectoryOverride = statsDirectory
        addTeardownBlock {
            try? FileManager.default.removeItem(at: statsDirectory)
        }
        testPlugin.implementation = implementation
        testPlugin.shareLaunchStateWithDownloads()
        testPlugin.configureDirectUpdateModeForTesting(mode)
        testPlugin.configureAutoSplashscreenForTesting(enabled: true, timeoutMs: timeoutMs)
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

    private func wait(_ seconds: TimeInterval) {
        RunLoop.main.run(until: Date().addingTimeInterval(seconds))
    }

    func testSplashTimeoutDoesNotRunInBackground() throws {
        let (testPlugin, _) = try makeSplashTimeoutPlugin(mode: "always")
        defer { clearDelayStorage() }
        testPlugin.triggerHideSplashscreenForTesting() // Closes the launch cycle and its 5 s budget.
        testPlugin.configureAutoSplashscreenForTesting(enabled: true, timeoutMs: 100)

        testPlugin.appMovedToBackground()
        wait(0.4)

        XCTAssertTrue(testPlugin.shouldUseDirectUpdateForTesting(consumeAtInstall: false), "background time must not expire the splashscreen")
        XCTAssertFalse(testPlugin.hasSplashscreenTimeoutScheduledForTesting())
    }

    func testSplashTimeoutStillExpiresInForeground() throws {
        let (testPlugin, _) = try makeSplashTimeoutPlugin(mode: "always")
        defer { clearDelayStorage() }
        testPlugin.triggerHideSplashscreenForTesting() // Closes the launch cycle and its 5 s budget.
        testPlugin.configureAutoSplashscreenForTesting(enabled: true, timeoutMs: 100)
        testPlugin.appMovedToBackground()
        testPlugin.markForegroundForTesting()

        testPlugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting()
        XCTAssertTrue(testPlugin.hasSplashscreenTimeoutScheduledForTesting())
        wait(0.4)

        XCTAssertFalse(testPlugin.hasSplashscreenTimeoutScheduledForTesting())
        XCTAssertFalse(testPlugin.shouldUseDirectUpdateForTesting(consumeAtInstall: false))
    }

    func testPausedSplashTimeoutResumesWithTheTimeLeft() throws {
        let (testPlugin, _) = try makeSplashTimeoutPlugin(mode: "onLaunch")
        defer { clearDelayStorage() }
        // The launch splashscreen is up and its direct update is spent, so background shows no new one.
        testPlugin.configureDirectUpdateModeForTesting("onLaunch", onLaunchDirectUpdateUsed: true)
        wait(0.2)

        testPlugin.appMovedToBackground()
        let remaining = try XCTUnwrap(testPlugin.splashscreenTimeoutRemainingForTesting)
        wait(0.2)

        XCTAssertLessThanOrEqual(remaining, 4.8)
        XCTAssertEqual(testPlugin.splashscreenTimeoutRemainingForTesting, remaining, "background time is free")
        testPlugin.markForegroundForTesting()
        testPlugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting()
        XCTAssertTrue(testPlugin.hasSplashscreenTimeoutScheduledForTesting(), "a visible splashscreen always keeps a timeout")
        XCTAssertEqual(testPlugin.splashscreenTimeoutRemainingForTesting, remaining)
    }

    func testPausedSplashTimeoutResumesWhenAutoUpdateWasDisabledMeanwhile() throws {
        let (testPlugin, _) = try makeSplashTimeoutPlugin(mode: "always")
        defer { clearDelayStorage() }
        testPlugin.appMovedToBackground()
        testPlugin.setUpdateUrlForTesting("")

        testPlugin.appMovedToForeground()

        XCTAssertTrue(testPlugin.hasSplashscreenTimeoutScheduledForTesting())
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

    func testExpiredAlwaysDownloadInstallsOnNextBackground() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin(mode: "always")
        defer { implementation.onDownloadStart = nil; clearDelayStorage() }
        implementation.onDownloadStart = { testPlugin.fireSplashscreenTimeoutForTesting() }

        testPlugin.backgroundDownload()

        XCTAssertEqual(testPlugin.reloadCalls, 0)
        XCTAssertEqual(implementation.currentBundleValue.getVersionName(), "1.0.0")
        assertDeferredBundleInstallsOnNextBackground(plugin: testPlugin, implementation: implementation, expectedBundleId: "downloaded-id")
    }

    private func useManifestResponse(_ implementation: SplashTimeoutCapgoUpdater) {
        implementation.latestResponse.manifest = [
            ManifestEntry(file_name: "index.html", file_hash: "hash", download_url: "https://example.com/index.html")
        ]
    }

    /// Runs the retries of any download, related or not, through an outage. False means it gave up after the quick attempts.
    private func ridesOutManifestOutage(_ plugin: CapacitorUpdaterPlugin, seconds: TimeInterval) -> Bool {
        var now: TimeInterval = 0
        let retries = ManifestRetries(
            clock: { now }, pause: { now += $0 }, shouldStop: { false }, launchWaiting: plugin.implementation.isLaunchWaitingForUpdate
        )
        var attempt = 1
        while now < seconds {
            guard retries.wait(afterAttempt: attempt, cleanGetFallback: false) else {
                XCTAssertEqual(attempt, ManifestRetries.quickAttempts)
                return false
            }
            attempt += 1
        }
        return true
    }

    func testManifestRetriesNeverChangeALaunchThatWaits() throws {
        // `atInstall` clears its own flag as soon as the check starts.
        for (mode, timeoutMs) in [("always", 5000), ("always", 0), ("atInstall", 0)] {
            let (testPlugin, implementation) = try makeSplashTimeoutPlugin(mode: mode, timeoutMs: timeoutMs)
            defer { implementation.onDownloadStart = nil; clearDelayStorage() }
            testPlugin.setWasRecentlyInstalledOrUpdatedForTesting(true)
            useManifestResponse(implementation)
            let splashTimer = testPlugin.hasSplashscreenTimeoutScheduledForTesting()
            XCTAssertEqual(splashTimer, timeoutMs > 0)
            XCTAssertEqual(ridesOutManifestOutage(testPlugin, seconds: 5), !splashTimer, "only a splash can wait before the check")
            implementation.onDownloadStart = {
                XCTAssertFalse(self.ridesOutManifestOutage(testPlugin, seconds: 1))
                XCTAssertFalse(self.ridesOutManifestOutage(testPlugin, seconds: 5))
                XCTAssertEqual(testPlugin.hasSplashscreenTimeoutScheduledForTesting(), splashTimer)
            }

            testPlugin.backgroundDownload()

            XCTAssertEqual(implementation.downloadCalls, 1)
            XCTAssertEqual(testPlugin.reloadCalls, 1, "the direct update still installs immediately")
            // The splash stays up until the new bundle is ready or its timeout fires.
            XCTAssertEqual(ridesOutManifestOutage(testPlugin, seconds: 5), !splashTimer)
            testPlugin.fireSplashscreenTimeoutForTesting()
            XCTAssertTrue(ridesOutManifestOutage(testPlugin, seconds: 5), "the launch no longer waits")
        }
    }

    func testManifestRetriesRideOutDropsOnceTheSplashTimedOut() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin(mode: "always")
        defer { implementation.onDownloadStart = nil; clearDelayStorage() }
        useManifestResponse(implementation)
        implementation.onDownloadStart = {
            testPlugin.fireSplashscreenTimeoutForTesting()
            XCTAssertTrue(self.ridesOutManifestOutage(testPlugin, seconds: 5))
            // Back in the app a new splash waits, although this check still cannot install directly.
            testPlugin.appMovedToBackground()
            testPlugin.appMovedToForeground()
            XCTAssertTrue(testPlugin.hasSplashscreenTimeoutScheduledForTesting())
            XCTAssertFalse(self.ridesOutManifestOutage(testPlugin, seconds: 5))
            XCTAssertTrue(testPlugin.hasSplashscreenTimeoutScheduledForTesting())
            testPlugin.fireSplashscreenTimeoutForTesting()
            XCTAssertTrue(self.ridesOutManifestOutage(testPlugin, seconds: 5))
        }

        testPlugin.backgroundDownload()

        XCTAssertEqual(implementation.downloadCalls, 1)
        XCTAssertEqual(testPlugin.reloadCalls, 0)
    }

    func testManifestRetriesRideOutDropsInTheDefaultBackgroundMode() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin(mode: "false")
        defer { implementation.onDownloadStart = nil; clearDelayStorage() }
        useManifestResponse(implementation)
        implementation.onDownloadStart = {
            XCTAssertTrue(self.ridesOutManifestOutage(testPlugin, seconds: 1))
            XCTAssertTrue(self.ridesOutManifestOutage(testPlugin, seconds: 5))
        }

        testPlugin.backgroundDownload()

        XCTAssertEqual(implementation.downloadCalls, 1)
    }

    func testLaunchThatJoinsAManualManifestDownloadKeepsQuickRetries() throws {
        // A persisted activation failure for 2.0.0 would skip the launch download entirely.
        let defaults = UserDefaults.standard
        let key = CapgoUpdater.failedActivationKey
        let previousFailure = defaults.object(forKey: key)
        defer { defaults.set(previousFailure, forKey: key) }
        defaults.removeObject(forKey: key)

        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: "hash", download_url: "https://example.com/index.html")
        ]
        let latest = AppVersion()
        latest.version = "2.0.0"
        latest.url = "https://example.com/m"
        latest.manifest = manifest
        let downloadEntered = expectation(description: "manual manifest download started")
        let waiterJoined = expectation(description: "launch joined the manual download")
        // Keep the manual download in flight through the join and retry assertions.
        // Only the test driver owns the deadlines, so the worker cannot time out first.
        let allowFinish = DispatchGroup()
        allowFinish.enter()
        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(Logger.quietForTests())
        updater.currentBundleValue = makeOnlyDownloadBundle(id: "current-id", version: "1.0.0", status: .SUCCESS)
        updater.latestResponse = latest
        // No bundle value: the download fails, so the launch ends without a reload.
        updater.onManifestDownloadStart = {
            downloadEntered.fulfill()
            allowFinish.wait()
        }
        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.shareLaunchStateWithDownloads()
        testPlugin.configureDirectUpdateModeForTesting("always")
        testPlugin.configureAutoSplashscreenForTesting(enabled: true, timeoutMs: 0)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        testPlugin.onCoalesceWaiterJoinedForTesting = { _ in waiterJoined.fulfill() }
        let manualDone = expectation(description: "manual download finished")
        let launchDone = expectation(description: "launch finished")
        launchDone.assertForOverFulfill = false
        testPlugin.onSendReadyToJs = { _ in launchDone.fulfill() }

        DispatchQueue.global(qos: .userInitiated).async {
            defer { manualDone.fulfill() }
            _ = try? testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/m", version: "2.0.0", sessionKey: "", checksum: "", manifestEntries: manifest
            )
        }
        wait(for: [downloadEntered], timeout: 5.0)
        XCTAssertTrue(ridesOutManifestOutage(testPlugin, seconds: 5), "a manual download alone gets the longer waits")

        testPlugin.backgroundDownload()
        wait(for: [waiterJoined], timeout: 5.0)
        XCTAssertFalse(ridesOutManifestOutage(testPlugin, seconds: 1))
        XCTAssertFalse(ridesOutManifestOutage(testPlugin, seconds: 5))

        allowFinish.leave()
        wait(for: [manualDone, launchDone], timeout: 5.0)
    }

    /// Control for the expired case: without a splash timeout, `always` installs the download immediately.
    func testUnexpiredAlwaysDownloadInstallsImmediately() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin(mode: "always")
        defer { clearDelayStorage() }

        testPlugin.backgroundDownload()

        XCTAssertEqual(implementation.downloadCalls, 1)
        XCTAssertEqual(implementation.stagePendingReloadCalls, 1)
        XCTAssertEqual(testPlugin.reloadCalls, 1)
        XCTAssertEqual(implementation.currentBundleValue.getVersionName(), "2.0.0")
        XCTAssertNil(implementation.lastSetNextBundleId)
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
            .map { decodeUpdaterEvent($0.name, data: $0.data) }
            .filter { $0.name == "set" }
            .compactMap { ($0.data?["bundle"] as? [String: Any])?["version"] as? String }
        // Only reload() publishes its activation; the superseded direct update must not emit set(2.0.0) after it.
        XCTAssertFalse(setBundleVersions.contains(directVersion))
        XCTAssertEqual(setBundleVersions.count, 1)
    }

    func testDirectUpdateIsSupersededByBackgroundInstallDuringItsReload() throws {
        let (testPlugin, implementation) = try makeSplashTimeoutPlugin()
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
            _ = implementation.setNextBundle(next: BundleInfo.ID_BUILTIN)
            var installed = false
            let installDone = DispatchSemaphore(value: 0)
            // A dedicated thread, not the shared global queue: earlier tests can leave its threads blocked in
            // app-ready waits, and on a loaded CI runner a queued job then may not start within the wait below.
            let installThread = Thread {
                installed = testPlugin.installNextForTesting()
                installDone.signal()
            }
            installThread.start()
            XCTAssertEqual(installDone.wait(timeout: .now() + 5), .success)
            XCTAssertTrue(installed)
        }

        testPlugin.backgroundDownload()

        XCTAssertTrue(backgroundInstalled)
        XCTAssertEqual(implementation.currentBundleValue.getId(), builtin.getId())
        let setBundleVersions = testPlugin.notifiedEvents
            .map { decodeUpdaterEvent($0.name, data: $0.data) }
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
            .map { decodeUpdaterEvent($0.name, data: $0.data) }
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
            .map { decodeUpdaterEvent($0.name, data: $0.data) }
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

    /// Test plugins log errors only: info lines block the test thread when xcodebuild drains the output pipe late.
    func testTestPluginsLogErrorsOnly() {
        XCTAssertEqual(TestableCapacitorUpdaterPlugin().logger.level, .error)
        XCTAssertEqual(Logger.quietForTests().level, .error)
    }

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
        updater.setLogger(Logger.quietForTests())

        let deleted = updater.delete(id: "../outside-target", removeInfo: true)

        XCTAssertFalse(deleted)
    }

    func testDeleteRemovesLegitimateInSandboxBundle() throws {
        let updater = CapgoUpdater()
        updater.setLogger(Logger.quietForTests())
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
        updater.setLogger(Logger.quietForTests())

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
        XCTAssertEqual(testPlugin.appReadyRawEventName, CapacitorUpdaterPlugin.updaterEvent)
    }

    func testSendReadyToJsWaitsOnlyWhenArmed() {
        let testPlugin = RealSendReadyCapacitorUpdaterPlugin()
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
        let start = Date()
        testPlugin.sendReadyToJs(current: bundle, msg: "update installed")

        DispatchQueue.global().async {
            for _ in 0..<120 {
                if testPlugin.notifiedEventNames.contains("appReady") {
                    expectation.fulfill()
                    return
                }
                Thread.sleep(forTimeInterval: 0.025)
            }
        }

        wait(for: [expectation], timeout: 3.0)
        XCTAssertGreaterThanOrEqual(Date().timeIntervalSince(start), 0.15)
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

        XCTAssertFalse(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(
                pageToken: "fresh-token",
                stalePage: true
            )
        ))
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(
                pageToken: "old-token",
                stalePageTokens: ["old-token"]
            )
        ))
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(
                pageToken: "old-origin-token",
                pageOriginMs: 1_900,
                reloadStartedAtWallMs: 2_000,
                reloadStartedAtMonoMs: 500,
                nowWallMs: 2_250,
                nowMonoMs: 750
            )
        ))
        XCTAssertTrue(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(
                pageToken: "clock-jump-token",
                pageOriginMs: 1_900,
                reloadStartedAtWallMs: 2_000,
                reloadStartedAtMonoMs: 500,
                nowWallMs: 5_000,
                nowMonoMs: 750
            )
        ))
        XCTAssertTrue(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(
                pageToken: "fresh-origin-token",
                pageOriginMs: 2_010,
                reloadStartedAtWallMs: 2_000,
                reloadStartedAtMonoMs: 500,
                nowWallMs: 2_250,
                nowMonoMs: 750
            )
        ))
        XCTAssertTrue(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(pageToken: "fresh-token")
        ))
        // When navigation commit tracking is active, outgoing-page calls before didCommit are rejected
        // even with a fresh token, wall-clock discontinuity, or missing metadata.
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(
                pageToken: "fresh-token",
                navigationTracked: true,
                navigationCommitted: false
            )
        ))
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(
                pageToken: "clock-jump-token",
                pageOriginMs: 1_900,
                reloadStartedAtWallMs: 2_000,
                reloadStartedAtMonoMs: 500,
                nowWallMs: 5_000,
                nowMonoMs: 750,
                navigationTracked: true,
                navigationCommitted: false
            )
        ))
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(
                navigationTracked: true,
                navigationCommitted: false
            )
        ))
        // Once the replacement WKNavigation commits, legacy earlier-v9 OTA bundles sending no metadata
        // are accepted, while stale tokens and stale origin timestamps remain rejected.
        XCTAssertTrue(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(
                navigationTracked: true,
                navigationCommitted: true
            )
        ))
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(
                pageToken: "old-token",
                stalePageTokens: ["old-token"],
                navigationTracked: true,
                navigationCommitted: true
            )
        ))
        XCTAssertFalse(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(
                pageToken: "old-origin-token",
                pageOriginMs: 1_900,
                reloadStartedAtWallMs: 2_000,
                reloadStartedAtMonoMs: 500,
                nowWallMs: 2_250,
                nowMonoMs: 750,
                navigationTracked: true,
                navigationCommitted: true
            )
        ))
        XCTAssertTrue(CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: true,
            expectedGeneration: 2,
            reportedGeneration: nil,
            context: CapacitorUpdaterPlugin.ReadyCallContext(
                pageToken: "fresh-token",
                navigationTracked: true,
                navigationCommitted: true
            )
        ))
    }

    private final class RecordingDelegationHandler: WebViewDelegationHandler {
        var didCommitCount = 0
        var decidePolicyCount = 0
        var onTerminate: (() -> Void)?

        func webView(_: WKWebView, didCommit _: WKNavigation!) {
            didCommitCount += 1
        }

        override func webView(
            _: WKWebView,
            decidePolicyFor _: WKNavigationAction,
            decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
        ) {
            decidePolicyCount += 1
            decisionHandler(.cancel)
        }

        override func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
            onTerminate?()
        }
    }

    private final class FakeObservableWebView: CapgoNavigationObservableWebView {
        var navigationDelegate: WKNavigationDelegate?
        var loadingObserversInstalled = 0
        var progressObserversInstalled = 0
        var loadingObserversInvalidated = 0
        var progressObserversInvalidated = 0
        private var loadingHandler: ((Bool?, Bool?, Double) -> Void)?
        private var progressHandler: ((Double?, Double?) -> Void)?

        func observeNavigationLoading(
            _ handler: @escaping (_ oldValue: Bool?, _ newValue: Bool?, _ estimatedProgress: Double) -> Void
        ) -> () -> Void {
            loadingObserversInstalled += 1
            loadingHandler = handler
            return { [weak self] in
                self?.loadingObserversInvalidated += 1
                self?.loadingHandler = nil
            }
        }

        func observeNavigationProgress(
            _ handler: @escaping (_ oldValue: Double?, _ newValue: Double?) -> Void
        ) -> () -> Void {
            progressObserversInstalled += 1
            progressHandler = handler
            return { [weak self] in
                self?.progressObserversInvalidated += 1
                self?.progressHandler = nil
            }
        }

        func fireLoading(old: Bool?, new: Bool?, estimatedProgress: Double) {
            loadingHandler?(old, new, estimatedProgress)
        }

        func fireProgress(old: Double?, new: Double?) {
            progressHandler?(old, new)
        }
    }

    func testNavigationCommitProxyWeakTargetAndDelegateConformance() {
        let ignoreNavigation: (WKNavigation?) -> Void = { _ in /* intentionally unused in unit test */ }
        var proxy: CapgoNavigationCommitProxy?
        do {
            let scopedHandler = WebViewDelegationHandler()
            proxy = CapgoNavigationCommitProxy(
                target: scopedHandler,
                onDidCommit: ignoreNavigation,
                onDidFail: ignoreNavigation
            )
            XCTAssertTrue(proxy?.target === scopedHandler)
            scopedHandler.cleanUp()
        }
        XCTAssertNil(proxy?.target)

        let selectors: [Selector] = [
            #selector(CapgoNavigationCommitProxy.webView(_:didCommit:)),
            #selector(CapgoNavigationCommitProxy.webView(_:decidePolicyFor:decisionHandler:)),
            #selector(CapgoNavigationCommitProxy.webView(_:didFail:withError:)),
            #selector(CapgoNavigationCommitProxy.webView(_:didFailProvisionalNavigation:withError:)),
            #selector(CapgoNavigationCommitProxy.webViewWebContentProcessDidTerminate(_:))
        ]
        for selector in selectors {
            XCTAssertTrue(proxy?.responds(to: selector) == true, "Missing delegate selector: \(selector)")
        }
    }

    func testInstallNavigationCommitProxyUsesKvoForCustomDelegationHandlerSubclass() throws {
        let plugin = TestableCapacitorUpdaterPlugin()
        let exactHandler = WebViewDelegationHandler()
        let customHandler = RecordingDelegationHandler()
        defer {
            exactHandler.cleanUp()
            customHandler.cleanUp()
        }

        XCTAssertEqual(plugin.installNavigationCommitProxyIfNeeded(webView: nil), .none)

        let exactWebView = FakeObservableWebView()
        exactWebView.navigationDelegate = exactHandler
        XCTAssertEqual(plugin.installNavigationCommitProxyIfNeeded(webView: exactWebView), .delegate)
        let installedProxy = try XCTUnwrap(exactWebView.navigationDelegate as? CapgoNavigationCommitProxy)
        XCTAssertTrue(installedProxy.target === exactHandler)
        XCTAssertEqual(exactWebView.loadingObserversInstalled, 0)
        XCTAssertEqual(exactWebView.progressObserversInstalled, 0)
        XCTAssertEqual(plugin.installNavigationCommitProxyIfNeeded(webView: exactWebView), .delegate)
        XCTAssertTrue(exactWebView.navigationDelegate === installedProxy)

        plugin.armReadyGuardForTesting(navigationTracked: true)
        installedProxy.onDidTerminate?()
        XCTAssertFalse(plugin.isReadyNavigationCommittedForTesting)
        installedProxy.onDidCommit?(nil)
        XCTAssertTrue(plugin.isReadyNavigationCommittedForTesting)

        let customWebView = FakeObservableWebView()
        customWebView.navigationDelegate = customHandler
        XCTAssertEqual(plugin.installNavigationCommitProxyIfNeeded(webView: customWebView), .kvo)
        XCTAssertTrue(customWebView.navigationDelegate === customHandler)
        XCTAssertEqual(customWebView.loadingObserversInstalled, 1)
        XCTAssertEqual(customWebView.progressObserversInstalled, 1)

        plugin.armReadyGuardForTesting(navigationTracked: false, kvoTracked: true)
        XCTAssertFalse(plugin.acceptsReadyCallForTesting())
        customWebView.fireProgress(old: 0.5, new: 0.1)
        customWebView.fireProgress(old: 0.1, new: 0.4)
        XCTAssertTrue(plugin.isReadyNavigationCommittedForTesting)
        XCTAssertTrue(plugin.acceptsReadyCallForTesting())

        customWebView.navigationDelegate = exactHandler
        XCTAssertEqual(plugin.installNavigationCommitProxyIfNeeded(webView: customWebView), .delegate)
        XCTAssertEqual(customWebView.loadingObserversInvalidated, 1)
        XCTAssertEqual(customWebView.progressObserversInvalidated, 1)
    }

    func testNotifyAppReadyReplaysKeepUrlPathWindowEventForLegacyBundles() throws {
        let plugin = TestableCapacitorUpdaterPlugin()
        let implementation = HealthStatsCapgoUpdater()
        implementation.setLogger(Logger.quietForTests())
        plugin.implementation = implementation
        plugin.setKeepUrlPathAfterReloadForTesting(true)

        let callEnabled = try XCTUnwrap(CAPPluginCall(
            callbackId: "ready-keep-enabled",
            options: [:],
            success: { _, _ in /* verified via emittedWindowEvents */ },
            error: { _ in XCTFail("notifyAppReady should resolve") }
        ))
        plugin.notifyAppReady(callEnabled)
        XCTAssertEqual(plugin.emittedWindowEvents.count, 1)
        XCTAssertEqual(plugin.emittedWindowEvents.last?.name, "CapacitorUpdaterKeepUrlPathAfterReload")
        XCTAssertEqual(plugin.emittedWindowEvents.last?.data, "{\"detail\":{\"enabled\":true}}")

        plugin.setKeepUrlPathAfterReloadForTesting(false)
        let callDisabled = try XCTUnwrap(CAPPluginCall(
            callbackId: "ready-keep-disabled",
            options: [:],
            success: { _, _ in /* verified via emittedWindowEvents */ },
            error: { _ in XCTFail("notifyAppReady should resolve") }
        ))
        plugin.notifyAppReady(callDisabled)
        XCTAssertEqual(plugin.emittedWindowEvents.count, 2)
        XCTAssertEqual(plugin.emittedWindowEvents.last?.name, "CapacitorUpdaterKeepUrlPathAfterReload")
        XCTAssertEqual(plugin.emittedWindowEvents.last?.data, "{\"detail\":{\"enabled\":false}}")

        plugin.armReadyGuardForTesting(navigationTracked: true)
        let staleCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "ready-stale",
            options: [:],
            success: { _, _ in /* ignored stale call still resolves */ },
            error: { _ in XCTFail("stale notifyAppReady should resolve without error") }
        ))
        plugin.notifyAppReady(staleCall)
        XCTAssertEqual(plugin.emittedWindowEvents.count, 2)
    }

    func testReadyGuardAcceptsReplacementCommitAfterContentProcessTermination() {
        let plugin = TestableCapacitorUpdaterPlugin()
        let initialNav = NSObject()
        let unrelatedNav = NSObject()
        let replacementNav = NSObject()

        plugin.armReadyGuardForTesting(navigationTracked: true)
        plugin.recordPendingReloadNavigationTokenForTesting(initialNav)

        XCTAssertFalse(plugin.acceptsReadyCallForTesting())
        plugin.handleNavigationCommittedToken(unrelatedNav)
        XCTAssertFalse(plugin.isReadyNavigationCommittedForTesting)

        plugin.handleWebContentProcessDidTerminate()
        XCTAssertFalse(plugin.isReadyNavigationCommittedForTesting)

        plugin.handleNavigationCommittedToken(replacementNav)
        XCTAssertTrue(plugin.isReadyNavigationCommittedForTesting)
        XCTAssertTrue(plugin.acceptsReadyCallForTesting())
        XCTAssertTrue(plugin.acceptsReadyCallForTesting(pageToken: "fresh-token"))
    }

    private func assertStrippedShakeSetters(_ plugin: CapacitorUpdaterPlugin) throws {
        for (name, setter) in [
            ("setShakeMenu", plugin.setShakeMenu),
            ("setShakeChannelSelector", plugin.setShakeChannelSelector)
        ] {
            for enabled in [true, false] {
                var resolved = false
                setter(try XCTUnwrap(CAPPluginCall(
                    callbackId: "shake-setter",
                    methodName: name,
                    options: ["enabled": enabled],
                    success: { _, _ in resolved = true },
                    error: { _ in XCTFail("Stripped shake setter should resolve") }
                )))
                XCTAssertTrue(resolved)
            }
            var rejected = false
            setter(try XCTUnwrap(CAPPluginCall(
                callbackId: "missing-enabled",
                methodName: name,
                options: [:],
                success: { _, _ in XCTFail("Missing enabled should reject") },
                error: { _ in rejected = true }
            )))
            XCTAssertTrue(rejected)
        }
    }

    #if !CAPGO_UPDATER_SHAKE_MENU
    private func assertStrippedPinchGesture() throws {
        final class PinchPlugin: TestableCapacitorUpdaterPlugin {
            override func getStringConfig(_ key: String, defaultValue: String) -> String {
                key == "shakeMenuGesture" ? "threeFingerPinch" : defaultValue
            }
        }

        var status: [String: Any]?
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "shake-menu-pinch",
            methodName: "isShakeMenuEnabled",
            options: [:],
            success: { result, _ in status = result?.data },
            error: { _ in XCTFail("Stripped pinch status should resolve") }
        ))
        PinchPlugin().isShakeMenuEnabled(call)
        XCTAssertEqual(status?["enabled"] as? Bool, false)
        XCTAssertEqual(status?["gesture"] as? String, "threeFingerPinch")
    }
    #endif

    func testStrippedBuildDisabledFeatureCompatibilityStubs() throws {
        let plugin = TestableCapacitorUpdaterPlugin()
        let methodNames = Set(plugin.pluginMethods.map(\.name))
        XCTAssertTrue(methodNames.contains("setShakeMenu"))
        XCTAssertTrue(methodNames.contains("setShakeChannelSelector"))
        XCTAssertTrue(methodNames.contains("isShakeMenuEnabled"))
        XCTAssertTrue(methodNames.contains("isShakeChannelSelectorEnabled"))
        XCTAssertTrue(methodNames.contains("resetPreview"))

        #if !CAPGO_UPDATER_SHAKE_MENU
        var warnings: [String] = []
        plugin.logger.level = .warn
        plugin.logger.setJSLogHandler { level, message in
            if level == "warn" { warnings.append(message) }
        }
        plugin.logger.setJSLogListenerReady(true)
        try assertStrippedShakeSetters(plugin)
        try assertStrippedPinchGesture()

        var shakeMenuResult: [String: Any]?
        let shakeMenuCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "shake-menu-stub",
            options: [:],
            success: { result, _ in shakeMenuResult = result?.data },
            error: { _ in XCTFail("isShakeMenuEnabled stub should resolve") }
        ))
        plugin.isShakeMenuEnabled(shakeMenuCall)
        XCTAssertEqual(shakeMenuResult?["enabled"] as? Bool, false)
        XCTAssertEqual(shakeMenuResult?["gesture"] as? String, "shake")
        XCTAssertEqual(warnings.count, 5)
        XCTAssertTrue(warnings.allSatisfy { $0.contains("keepShakeMenu") && $0.contains("stripShakeMenu") })

        var selectorResult: [String: Any]?
        let selectorCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "shake-selector-stub",
            options: [:],
            success: { result, _ in selectorResult = result?.data },
            error: { _ in XCTFail("isShakeChannelSelectorEnabled stub should resolve") }
        ))
        plugin.isShakeChannelSelectorEnabled(selectorCall)
        XCTAssertEqual(selectorResult?["enabled"] as? Bool, false)
        #endif

        #if !CAPGO_UPDATER_PREVIEW
        var resetResolved = false
        let resetCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "reset-preview-stub",
            options: [:],
            success: { _, _ in resetResolved = true },
            error: { _ in XCTFail("resetPreview stub should resolve") }
        ))
        plugin.resetPreview(resetCall)
        XCTAssertTrue(resetResolved)
        #endif
    }

    func testReadyGuardKvoFallbackTracksCommitForCustomDelegates() {
        let plugin = TestableCapacitorUpdaterPlugin()
        plugin.armReadyGuardForTesting(navigationTracked: false, kvoTracked: true)

        // Under approximate KVO fallback, fresh-token calls must not wait for WebKit KVO ordering,
        // while stale-page calls remain rejected and legacy untagged calls wait for observed commit.
        XCTAssertTrue(plugin.acceptsReadyCallForTesting(pageToken: "fresh-token"))
        XCTAssertFalse(plugin.acceptsReadyCallForTesting(pageToken: "fresh-token", stalePage: true))

        // Provisional progress (<= 0.1) must not commit the replacement navigation for legacy untagged calls.
        plugin.handleKvoEstimatedProgressChange(oldValue: 0.0, newValue: 0.1)
        XCTAssertFalse(plugin.isReadyNavigationCommittedForTesting)
        XCTAssertFalse(plugin.acceptsReadyCallForTesting())

        // Failed provisional load (0.1 -> 0.0, isLoading true -> false) must not commit.
        plugin.handleKvoIsLoadingChange(oldValue: false, newValue: true, estimatedProgress: 0.1)
        plugin.handleKvoEstimatedProgressChange(oldValue: 0.1, newValue: 0.0)
        plugin.handleKvoIsLoadingChange(oldValue: true, newValue: false, estimatedProgress: 0.0)
        XCTAssertFalse(plugin.isReadyNavigationCommittedForTesting)
        XCTAssertFalse(plugin.acceptsReadyCallForTesting())

        // Advancing progress past 0.1 after reload start commits the load for legacy untagged calls.
        plugin.handleKvoEstimatedProgressChange(oldValue: 0.1, newValue: 0.5)
        XCTAssertTrue(plugin.isReadyNavigationCommittedForTesting)
        XCTAssertTrue(plugin.acceptsReadyCallForTesting())

        // Fast completion transitioning isLoading true -> false at 1.0 also commits.
        plugin.armReadyGuardForTesting(navigationTracked: false, kvoTracked: true)
        plugin.handleKvoIsLoadingChange(oldValue: false, newValue: true, estimatedProgress: 0.1)
        plugin.handleKvoIsLoadingChange(oldValue: true, newValue: false, estimatedProgress: 1.0)
        XCTAssertTrue(plugin.isReadyNavigationCommittedForTesting)
        XCTAssertTrue(plugin.acceptsReadyCallForTesting())
    }

    func testToDictBuildersWithoutMirror() {
        let scheme = "https"
        let host = "example.com"
        let indexUrl = "\(scheme)://\(host)/index.html"
        let bundleUrl = "\(scheme)://\(host)/bundle.zip"

        let setChannel = SetChannel()
        setChannel.status = "ok"
        setChannel.error = "none"
        setChannel.message = "saved"
        XCTAssertEqual(setChannel.toDict() as? [String: String], [
            "status": "ok",
            "error": "none",
            "message": "saved"
        ])

        let getChannel = GetChannel()
        getChannel.channel = "beta"
        getChannel.status = "ok"
        getChannel.error = ""
        getChannel.message = "active"
        getChannel.allowSet = false
        let getChannelDict = getChannel.toDict()
        XCTAssertEqual(getChannelDict["channel"] as? String, "beta")
        XCTAssertEqual(getChannelDict["status"] as? String, "ok")
        XCTAssertEqual(getChannelDict["error"] as? String, "")
        XCTAssertEqual(getChannelDict["message"] as? String, "active")
        XCTAssertEqual(getChannelDict["allowSet"] as? Bool, false)

        let listChannels = ListChannels()
        listChannels.channels = [["name": "prod"]]
        listChannels.error = "err"
        let listChannelsDict = listChannels.toDict()
        XCTAssertEqual((listChannelsDict["channels"] as? [[String: String]])?.first?["name"], "prod")
        XCTAssertEqual(listChannelsDict["error"] as? String, "err")

        let partialEntry = ManifestEntry(file_name: "index.html", file_hash: nil, download_url: indexUrl)
        let partialDict = partialEntry.toDict()
        XCTAssertEqual(Set(partialDict.keys), Set(["file_name", "file_hash", "download_url"]))
        XCTAssertEqual(partialDict["file_name"] as? String, "index.html")
        XCTAssertEqual(partialDict["download_url"] as? String, indexUrl)
        XCTAssertNil(partialDict["file_hash"] as? String)

        let appVersion = AppVersion()
        appVersion.version = "1.2.3"
        appVersion.checksum = "abc"
        appVersion.url = bundleUrl
        appVersion.statusCode = 200
        appVersion.sessionKey = "key"
        appVersion.major = true
        appVersion.manifest = [partialEntry]
        appVersion.comment = "release"
        let versionDict = appVersion.toDict()
        XCTAssertEqual(versionDict["version"] as? String, "1.2.3")
        XCTAssertEqual(versionDict["checksum"] as? String, "abc")
        XCTAssertEqual(versionDict["url"] as? String, bundleUrl)
        XCTAssertEqual(versionDict["statusCode"] as? Int, 200)
        XCTAssertEqual(versionDict["sessionKey"] as? String, "key")
        XCTAssertEqual(versionDict["major"] as? Bool, true)
        XCTAssertEqual(versionDict["comment"] as? String, "release")
        XCTAssertNil(versionDict["message"])
        XCTAssertNil(versionDict["breaking"])
        let manifestArray = versionDict["manifest"] as? [[String: Any]]
        XCTAssertEqual(manifestArray?.count, 1)
        XCTAssertEqual(manifestArray?.first?["file_name"] as? String, "index.html")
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

        concurrentPlugin.download(call)
        XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)

        concurrentPlugin.backgroundDownload()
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
            _ = allowManifestFinish.wait(timeout: .now() + 5.0)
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

        testPlugin.backgroundDownload()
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

    func testManifestDescriptorRejectsEquivalentTargetsBeforeDownload() throws {
        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(Logger(withTag: "TestLogger", options: Logger.Options(level: .silent)))
        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater

        for names in [["assets/app.js", "assets/app.js.br"], ["assets/Café.js", "assets/./CAFE\u{301}.JS.br"]] {
            let entries = names.map {
                ManifestEntry(file_name: $0, file_hash: "hash", download_url: "https://example.com/file")
            }
            XCTAssertThrowsError(try testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/m",
                version: "6.0.0",
                sessionKey: "",
                checksum: "",
                manifestEntries: entries
            )) { error in
                XCTAssertEqual((error as NSError).domain, "ManifestEntryError")
                XCTAssertEqual((error as NSError).code, 3)
            }
        }
        XCTAssertEqual(updater.manifestDownloadCalls, 0)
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

        testPlugin.backgroundDownload()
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
            let waiterJoined = OnceSignal()
            let allowFinish = OnceSignal()

            let updater = CoalescingDownloadCapgoUpdater()
            updater.setLogger(testLogger)
            updater.zipDownloadBundles = [
                BundleInfo(id: "padded-id", version: " 8.0.0 ", status: .PENDING, downloaded: Date(), checksum: "abc123"),
                BundleInfo(id: "trimmed-id", version: "8.0.0", status: .PENDING, downloaded: Date(), checksum: "abc123")
            ]
            updater.onDownloadStart = {
                if downloadEntered.signal() {
                    _ = allowFinish.wait(timeout: .now() + 5.0)
                }
            }

            let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
            testPlugin.implementation = updater
            testPlugin.onCoalesceWaiterJoinedForTesting = { _ in waiterJoined.signal() }

            let firstDone = expectation(description: "padded version finished")
            let secondDone = expectation(description: "trimmed version finished")
            var firstVersion: String?
            var secondVersion: String?

            DispatchQueue.global(qos: .userInitiated).async {
                defer { firstDone.fulfill() }
                firstVersion = try? testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/update-8.0.0.zip",
                    version: " 8.0.0 ",
                    sessionKey: "",
                    checksum: "abc123",
                    manifestEntries: nil
                ).getVersionName()
            }
            XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)

            DispatchQueue.global(qos: .userInitiated).async {
                defer { secondDone.fulfill() }
                secondVersion = try? testPlugin.downloadBundleForTesting(
                    urlString: "https://example.com/update-8.0.0.zip",
                    version: "8.0.0",
                    sessionKey: "",
                    checksum: "abc123",
                    manifestEntries: nil
                ).getVersionName()
            }
            XCTAssertEqual(waiterJoined.wait(timeout: .now() + 5.0), .success)
            XCTAssertEqual(updater.downloadCalls, 1)

            allowFinish.signal()
            wait(for: [firstDone, secondDone], timeout: 5.0)

            XCTAssertEqual(firstVersion, " 8.0.0 ")
            XCTAssertEqual(secondVersion, "8.0.0")
            XCTAssertEqual(updater.downloadCalls, 2)
        }

        // 2. Undecodable sessionKey fails immediately even when a valid encrypted download is in flight.
        do {
            let directory = try XCTUnwrap(CliCryptoFixtureTests.fixtureDirectories().first)
            let json = try Data(contentsOf: directory.appendingPathComponent("cli-crypto.json"))
            let fixture = try XCTUnwrap(try JSONSerialization.jsonObject(with: json) as? [String: Any])
            let publicKeyPem = try XCTUnwrap(fixture["publicKey"] as? String)
            let bundle = try XCTUnwrap((fixture["bundles"] as? [[String: Any]])?.first)
            let encryptedChecksumHex = try XCTUnwrap(bundle["checksum"] as? String)
            let expectedDecryptedChecksum = try XCTUnwrap(bundle["sha256"] as? String)
            let validSessionKey = try XCTUnwrap(bundle["ivSessionKey"] as? String)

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

    func testFailedManifestSharesReorderedSourcesAndRetriesChangedSources() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let index = ManifestEntry(file_name: "index.html", file_hash: "index", download_url: "https://cdn.example.com/index")
        let app = ManifestEntry(file_name: "app.js", file_hash: "app", download_url: "https://cdn.example.com/app?sig=1")
        let refreshed = ManifestEntry(file_name: "app.js", file_hash: "app", download_url: "https://cdn.example.com/app?sig=2")
        let changed = ManifestEntry(file_name: "app.js", file_hash: "new", download_url: app.download_url)

        for (entry, waiterCount, expectedCalls) in [(app, 4, 1), (refreshed, 1, 2), (changed, 1, 2)] {
            let entered = OnceSignal()
            let release = OnceSignal()
            let joined = expectation(description: "manifest waiters joined")
            joined.expectedFulfillmentCount = waiterCount
            let done = expectation(description: "manifest callers failed")
            done.expectedFulfillmentCount = waiterCount + 1
            let updater = CoalescingDownloadCapgoUpdater()
            updater.setLogger(testLogger)
            updater.onManifestDownloadStart = {
                if entered.signal() {
                    _ = release.wait(timeout: .now() + 5)
                }
            }
            let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
            testPlugin.implementation = updater
            testPlugin.onCoalesceWaiterJoinedForTesting = { _ in joined.fulfill() }

            func start(_ manifest: [ManifestEntry]) {
                DispatchQueue.global(qos: .userInitiated).async {
                    defer { done.fulfill() }
                    XCTAssertNil(try? testPlugin.downloadBundleForTesting(
                        urlString: "https://example.com/m",
                        version: "6.0.0",
                        sessionKey: "",
                        checksum: "",
                        manifestEntries: manifest
                    ))
                }
            }

            start([index, app])
            XCTAssertEqual(entered.wait(timeout: .now() + 5), .success)
            for _ in 0..<waiterCount {
                start([entry, index])
            }
            wait(for: [joined], timeout: 5)
            release.signal()
            wait(for: [done], timeout: 5)
            XCTAssertEqual(updater.manifestDownloadCalls, expectedCalls)
        }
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
            _ = allowFinish.wait(timeout: .now() + 5.0)
        }

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        let bgRejected = expectation(description: "backgroundDownload rejected retained ERROR bundle")
        testPlugin.onSendReadyToJs = { msg in
            if msg == "Latest version is in error state. Aborting update." {
                bgRejected.fulfill()
            }
        }

        let jsDone = expectation(description: "JS download succeeded")
        DispatchQueue.global(qos: .userInitiated).async {
            defer { jsDone.fulfill() }
            _ = try? testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/update-9.1.0.zip",
                version: "9.1.0",
                sessionKey: "",
                checksum: "abc123",
                manifestEntries: nil
            )
        }
        XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)

        testPlugin.backgroundDownload()
        wait(for: [bgRejected], timeout: 5.0)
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

        // These checks are sequential. Run the mocked transfers inline so queue latency
        // cannot determine whether the second check observes the completed bundle.
        let testPlugin = ManifestReusePlugin()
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

        XCTAssertEqual(testPlugin.backgroundDownload(), .queued)
        XCTAssertEqual(testPlugin.readyCount, 1)

        XCTAssertEqual(updater.manifestDownloadCalls, 2)
        XCTAssertEqual(updater.lastSetNextBundleId, "manifest-b-id")

        // A subsequent backgroundDownload requesting the same manifest B should reuse it.
        updater.existingBundleValue = manifestBBundle
        XCTAssertEqual(testPlugin.backgroundDownload(), .queued)
        XCTAssertEqual(testPlugin.readyCount, 2)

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
        updater.onDownloadStart = {
            updater.existingBundleValue = jsBundle
            downloadEntered.signal()
            _ = allowFinish.wait(timeout: .now() + 5.0)
        }

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        let bgRejected = expectation(description: "backgroundDownload rejected retained ERROR bundle listed second")
        testPlugin.onSendReadyToJs = { msg in
            if msg == "Latest version is in error state. Aborting update." {
                bgRejected.fulfill()
            }
        }

        let jsDone = expectation(description: "JS download succeeded")
        DispatchQueue.global(qos: .userInitiated).async {
            defer { jsDone.fulfill() }
            _ = try? testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/update-9.3.0.zip",
                version: "9.3.0",
                sessionKey: "",
                checksum: "abc123",
                manifestEntries: nil
            )
        }
        XCTAssertEqual(downloadEntered.wait(timeout: .now() + 5.0), .success)
        XCTAssertEqual(updater.getBundleInfoByVersionName(version: "9.3.0")?.getId(), "js-9.3.0")

        testPlugin.backgroundDownload()
        wait(for: [bgRejected], timeout: 5.0)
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
        // Fail deterministically if backgroundDownload performs an unlocked getBundleInfoByVersionName
        // lookup after snapshotVersionDownloadState releases downloadLock.
        updater.onStoredBundleLookup = {
            XCTAssertEqual(jsManifestPersisted.wait(timeout: .now() + 0.5), .success)
        }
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

    func testBackgroundDownloadDoesNotReuseManifestBundlePublishedAfterSnapshot() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        let current = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "cur")
        let manifestABundle = BundleInfo(id: "late-manifest-a", version: "9.4.1", status: .PENDING, downloaded: Date(), checksum: "")
        let manifestBBundle = BundleInfo(id: "late-manifest-b", version: "9.4.1", status: .PENDING, downloaded: Date(), checksum: "")
        let manifestA = [
            ManifestEntry(file_name: "index.html", file_hash: "late-hash-a", download_url: "https://example.com/a/index.html")
        ]
        let manifestB = [
            ManifestEntry(file_name: "index.html", file_hash: "late-hash-b", download_url: "https://example.com/b/index.html")
        ]
        let latest = AppVersion()
        latest.version = "9.4.1"
        latest.url = "https://example.com/manifest-9.4.1"
        latest.manifest = manifestB

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.manifestBundlesByFirstHash = [
            "late-hash-a": manifestABundle,
            "late-hash-b": manifestBBundle
        ]

        let testPlugin = ManifestReusePlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        // The snapshot sees no stored bundle and no flight. Manifest A then completes in full, fingerprint included,
        // just before the background check acquires its slot and checks for reusable bundles.
        var snapshotLookups = 0
        updater.onVersionLookup = { snapshotLookups += 1 }
        var snapshotLookupsBeforePublish: Int?
        var publishedBundleId: String?
        testPlugin.onDownloadSlotAcquireAttemptForTesting = { [weak updater, weak testPlugin] _ in
            guard let updater, let testPlugin, snapshotLookupsBeforePublish == nil else {
                return
            }
            snapshotLookupsBeforePublish = snapshotLookups
            publishedBundleId = try? testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/manifest-9.4.1",
                version: "9.4.1",
                sessionKey: "",
                checksum: "",
                manifestEntries: manifestA
            ).getId()
            updater.existingBundleValue = manifestABundle
        }

        XCTAssertEqual(testPlugin.backgroundDownload(), .queued)
        XCTAssertEqual(testPlugin.readyCount, 1)

        XCTAssertEqual(snapshotLookupsBeforePublish, 1)
        XCTAssertEqual(publishedBundleId, "late-manifest-a")
        XCTAssertEqual(updater.manifestDownloadCalls, 2)
        XCTAssertEqual(updater.lastSetNextBundleId, "late-manifest-b")
    }

    func testBackgroundDownloadKeepsMatchingManifestOverQueuedBundleWithOtherManifest() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        let current = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "cur")
        let manifestABundle = BundleInfo(id: "queued-manifest-a", version: "9.4.2", status: .PENDING, downloaded: Date(), checksum: "")
        let manifestBBundle = BundleInfo(id: "queued-manifest-b", version: "9.4.2", status: .PENDING, downloaded: Date(), checksum: "")
        let manifestA = [
            ManifestEntry(file_name: "index.html", file_hash: "queued-hash-a", download_url: "https://example.com/a/index.html")
        ]
        let manifestB = [
            ManifestEntry(file_name: "index.html", file_hash: "queued-hash-b", download_url: "https://example.com/b/index.html")
        ]
        let latest = AppVersion()
        latest.version = "9.4.2"
        latest.url = "https://example.com/manifest-9.4.2"
        latest.manifest = manifestB

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.manifestBundlesByFirstHash = [
            "queued-hash-a": manifestABundle,
            "queued-hash-b": manifestBBundle
        ]

        let testPlugin = ManifestReusePlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        // Manifest A is stored and queued when the snapshot runs.
        _ = try testPlugin.downloadBundleForTesting(
            urlString: "https://example.com/manifest-9.4.2",
            version: "9.4.2",
            sessionKey: "",
            checksum: "",
            manifestEntries: manifestA
        )
        updater.existingBundleValue = manifestABundle
        updater.queuedBundleValue = manifestABundle

        // Manifest B completes after the snapshot, before the slot owner checks for a reusable copy.
        var published = false
        testPlugin.onDownloadSlotAcquireAttemptForTesting = { [weak updater, weak testPlugin] _ in
            guard let updater, let testPlugin, !published else {
                return
            }
            published = true
            _ = try? testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/manifest-9.4.2",
                version: "9.4.2",
                sessionKey: "",
                checksum: "",
                manifestEntries: manifestB
            )
            updater.existingBundleValue = manifestBBundle
            updater.additionalVersionBundles = [manifestABundle]
        }

        XCTAssertEqual(testPlugin.backgroundDownload(), .queued)
        XCTAssertEqual(testPlugin.readyCount, 1)
        XCTAssertTrue(published)
        XCTAssertEqual(updater.manifestDownloadCalls, 2)
        XCTAssertEqual(updater.lastSetNextBundleId, "queued-manifest-b")
    }

    func testBackgroundDownloadDoesNotReplaceDeletingManifestBundlePastRetryCap() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        let current = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "cur")
        let manifestABundle = BundleInfo(id: "capped-manifest-a", version: "9.4.3", status: .PENDING, downloaded: Date(), checksum: "")
        let manifestBBundle = BundleInfo(id: "capped-manifest-b", version: "9.4.3", status: .PENDING, downloaded: Date(), checksum: "")
        let manifestA = [
            ManifestEntry(file_name: "index.html", file_hash: "capped-hash-a", download_url: "https://example.com/a/index.html")
        ]
        let manifestB = [
            ManifestEntry(file_name: "index.html", file_hash: "capped-hash-b", download_url: "https://example.com/b/index.html")
        ]
        let latest = AppVersion()
        latest.version = "9.4.3"
        latest.url = "https://example.com/manifest-9.4.3"
        latest.manifest = manifestB

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.manifestBundlesByFirstHash = [
            "capped-hash-a": manifestABundle,
            "capped-hash-b": manifestBBundle
        ]

        let testPlugin = ManifestReusePlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        defer { updater.resetIncompleteDownloadRetryCount(version: "9.4.3") }

        // Manifest A completed, then its deletion failed and left the row DELETING with its fingerprint recorded.
        _ = try testPlugin.downloadBundleForTesting(
            urlString: "https://example.com/manifest-9.4.3",
            version: "9.4.3",
            sessionKey: "",
            checksum: "",
            manifestEntries: manifestA
        )
        updater.existingBundleValue = BundleInfo(
            id: "capped-manifest-a",
            version: "9.4.3",
            status: .DELETING,
            downloaded: Date(),
            checksum: ""
        )
        updater.resetIncompleteDownloadRetryCount(version: "9.4.3")
        for _ in 0..<CapgoUpdater.maxIncompleteDownloadRetries {
            updater.incrementIncompleteDownloadRetryCount(version: "9.4.3")
        }

        XCTAssertEqual(testPlugin.backgroundDownload(), .queued)
        XCTAssertEqual(testPlugin.readyCount, 1)
        XCTAssertEqual(updater.manifestDownloadCalls, 1)
        XCTAssertEqual(updater.setNextBundleCalls, 0)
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

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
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

        let slotAttemptLock = NSLock()
        var backgroundSlotAttempts = 0
        testPlugin.onDownloadSlotAcquireAttemptForTesting = { _ in
            slotAttemptLock.lock()
            backgroundSlotAttempts += 1
            slotAttemptLock.unlock()
        }
        let bgFinished = expectation(description: "background reused manifest B")
        updater.onSetNextBundle = { bgFinished.fulfill() }
        testPlugin.backgroundDownload()
        wait(for: [bgFinished], timeout: 5.0)

        XCTAssertEqual(updater.manifestDownloadCalls, 2)
        XCTAssertEqual(updater.lastSetNextBundleId, "copies-manifest-b")
        // The snapshot itself picked the matching copy, so the check never needed a download slot.
        slotAttemptLock.lock()
        XCTAssertEqual(backgroundSlotAttempts, 0)
        slotAttemptLock.unlock()
    }

    func testBackgroundDownloadDoesNotCarryForwardQueuedBundleWithDifferentManifestContent() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        let current = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "cur")
        let manifestABundle = BundleInfo(id: "queued-manifest-a", version: "9.8.0", status: .PENDING, downloaded: Date(), checksum: "")
        let manifestBBundle = BundleInfo(id: "disk-manifest-b", version: "9.8.0", status: .PENDING, downloaded: Date(), checksum: "")
        let manifestA = [
            ManifestEntry(file_name: "index.html", file_hash: "queued-hash-a", download_url: "https://example.com/a/index.html")
        ]
        let manifestB = [
            ManifestEntry(file_name: "index.html", file_hash: "queued-hash-b", download_url: "https://example.com/b/index.html")
        ]
        let latest = AppVersion()
        latest.version = "9.8.0"
        latest.url = "https://example.com/manifest-9.8.0"
        latest.manifest = manifestB

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.manifestBundlesByFirstHash = [
            "queued-hash-a": manifestABundle,
            "queued-hash-b": manifestBBundle
        ]

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        for manifest in [manifestA, manifestB] {
            _ = try testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/manifest-9.8.0",
                version: "9.8.0",
                sessionKey: "",
                checksum: "",
                manifestEntries: manifest
            )
        }
        updater.existingBundleValue = manifestBBundle
        updater.queuedBundleValue = manifestABundle
        let bgFinished = expectation(description: "background selected manifest B over queued manifest A")
        updater.onSetNextBundle = { bgFinished.fulfill() }
        testPlugin.backgroundDownload()
        wait(for: [bgFinished], timeout: 5.0)

        XCTAssertEqual(updater.manifestDownloadCalls, 2)
        XCTAssertEqual(updater.lastSetNextBundleId, "disk-manifest-b")
    }

    func testBackgroundDownloadFetchesOfferedManifestWhenUnrecordedQueuedBundleReplacesMismatchedCopy() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)

        let current = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "cur")
        let missingManifestABundle = BundleInfo(id: "missing-manifest-a", version: "9.9.0", status: .PENDING, downloaded: Date(), checksum: "")
        let unrecordedQueuedBundle = BundleInfo(id: "unrecorded-queued-a", version: "9.9.0", status: .PENDING, downloaded: Date(), checksum: "")
        let freshManifestBBundle = BundleInfo(id: "fresh-manifest-b", version: "9.9.0", status: .PENDING, downloaded: Date(), checksum: "")
        let manifestA = [
            ManifestEntry(file_name: "index.html", file_hash: "unrecorded-hash-a", download_url: "https://example.com/a/index.html")
        ]
        let manifestB = [
            ManifestEntry(file_name: "index.html", file_hash: "unrecorded-hash-b", download_url: "https://example.com/b/index.html")
        ]
        let latest = AppVersion()
        latest.version = "9.9.0"
        latest.url = "https://example.com/manifest-9.9.0"
        latest.manifest = manifestB

        let updater = CoalescingDownloadCapgoUpdater()
        updater.setLogger(testLogger)
        updater.currentBundleValue = current
        updater.latestResponse = latest
        updater.manifestBundlesByFirstHash = [
            "unrecorded-hash-a": missingManifestABundle,
            "unrecorded-hash-b": freshManifestBBundle
        ]

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")

        _ = try testPlugin.downloadBundleForTesting(
            urlString: "https://example.com/manifest-9.9.0",
            version: "9.9.0",
            sessionKey: "",
            checksum: "",
            manifestEntries: manifestA
        )
        updater.existingBundleValue = missingManifestABundle.setStatus(status: BundleStatus.DELETED.storedValue)
        updater.queuedBundleValue = unrecordedQueuedBundle

        let bgFinished = expectation(description: "background fetched manifest B over unrecorded queued copy")
        updater.onSetNextBundle = { bgFinished.fulfill() }
        testPlugin.backgroundDownload()
        wait(for: [bgFinished], timeout: 5.0)

        XCTAssertEqual(updater.manifestDownloadCalls, 2)
        XCTAssertEqual(updater.lastSetNextBundleId, "fresh-manifest-b")
    }

    func testBackgroundDownloadRejectsVersionMarkedErrorWhileWaitingOnSharedDownload() throws {
        let testLogger = Logger(withTag: "TestLogger", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        let waiterJoined = expectation(description: "background check joined the JS download")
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

        let testPlugin = ConcurrentDownloadCapacitorUpdaterPlugin()
        testPlugin.implementation = updater
        testPlugin.setAutoUpdateModeForTesting(CapacitorUpdaterPlugin.autoUpdateModeBackground)
        testPlugin.setUpdateUrlForTesting("https://example.com/channel")
        updater.onDownloadStart = { [weak testPlugin] in
            _ = testPlugin?.backgroundDownload()
            XCTAssertEqual(allowFinish.wait(timeout: .now() + 5.0), .success)
        }
        testPlugin.onCoalesceWaiterJoinedForTesting = { [weak updater] _ in
            // Change the version after the waiter captures the flight and before the owner can finish.
            updater?.additionalVersionBundles = [markedError]
            updater?.existingBundleValue = jsBundle
            allowFinish.signal()
            waiterJoined.fulfill()
        }

        let bgRejected = expectation(description: "backgroundDownload rejected the version marked ERROR during the wait")
        testPlugin.onSendReadyToJs = { msg in
            if msg == "Latest version is in error state. Aborting update." {
                bgRejected.fulfill()
            }
        }

        let jsDone = expectation(description: "JS download finished")
        Thread.detachNewThread {
            defer { jsDone.fulfill() }
            _ = try? testPlugin.downloadBundleForTesting(
                urlString: "https://example.com/update-9.7.0.zip",
                version: "9.7.0",
                sessionKey: "",
                checksum: "abc123",
                manifestEntries: nil
            )
        }
        wait(for: [waiterJoined, bgRejected, jsDone], timeout: 5.0)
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

}

/// A one-shot latch the test thread opens for download threads (or the reverse).
/// Waiters poll a flag instead of blocking on a DispatchGroup, semaphore or condition. A blocking wait from a
/// userInitiated download thread on a primitive created or entered by the Default-QoS test thread is a priority
/// inversion for Xcode's Thread Performance Checker, which SwiftPM test runs inject. On CI, capturing and
/// symbolicating each report stalled the process for 10-20s, so the coalescing tests' 5s waits timed out.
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
    var onVersionLookup: (() -> Void)?
    var onStoredBundleLookup: (() -> Void)?
    var queuedBundleValue: BundleInfo?
    var zipDownloadBundles: [BundleInfo?] = []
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
        let bundle: BundleInfo? = index < zipDownloadBundles.count
            ? zipDownloadBundles[index]
            : downloadedBundleValue
        stateLock.unlock()

        onDownloadStart?()
        if let bundle {
            return bundle
        }
        throw NSError(domain: "CapacitorUpdaterPluginTests", code: 1)
    }

    override func getBundleInfoByVersionName(version: String) -> BundleInfo? {
        onStoredBundleLookup?()
        return super.getBundleInfoByVersionName(version: version)
    }

    override func getBundleInfosByVersionName(version: String) -> [BundleInfo] {
        onVersionLookup?()
        return super.getBundleInfosByVersionName(version: version)
    }

    override func getNextBundle() -> BundleInfo? {
        stateLock.lock()
        let queued = queuedBundleValue
        stateLock.unlock()
        if let queued {
            return queued
        }
        return super.getNextBundle()
    }

    override func isBundleOnDisk(id: String) -> Bool {
        stateLock.lock()
        let queuedId = queuedBundleValue?.getId()
        stateLock.unlock()
        if queuedId == id {
            return true
        }
        return super.isBundleOnDisk(id: id)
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

    override func beginDownloadBackgroundTask() {}
    override func endBackGroundTask() {}
    override func notifyListeners(_ eventName: String, data: [String: Any]?, retainUntilConsumed retain: Bool) {
        let event = decodeUpdaterEvent(eventName, data: data)
        guard event.name == "updateAvailable", let bundle = event.data?["bundle"] as? [String: Any] else {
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
